package com.example.quant.agent.journal;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.replay.MarketCandle1mEntity;
import com.example.quant.replay.MarketCandle1mRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Read-only study of decisions. Outcomes and model reports are never inputs to order generation. */
@Service
public class DecisionReview {
    private static final Comparator<Event> RECEIPTS = Comparator.comparing(Event::at).thenComparingLong(Event::id);
    private static final Set<String> SIGNALS = Set.of("PREPARED", "REJECTED", "PAPER_ENTRY", "PAPER", "PASSED",
            "AUTHORIZED", "OPEN", "HOLD_REVIEW", "EXCHANGE_REJECTED", "PENDING");
    private final DecisionJournal journal;
    private final MarketCandle1mRepository candles;
    private final JournalReportSource reports;
    private final FillJournalRelay relay;

    public DecisionReview(DecisionJournal journal, MarketCandle1mRepository candles, JournalReportSource reports) {
        this(journal, candles, reports, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DecisionReview(DecisionJournal journal, MarketCandle1mRepository candles, JournalReportSource reports,
                          FillJournalRelay relay) {
        this.relay = relay;
        this.journal = journal;
        this.candles = candles;
        this.reports = reports;
    }

    public record Sample(String decisionId, String symbol, String stage, String side, String regime,
                         String aiDirection, Instant at, BigDecimal reference, BigDecimal return15Pct,
                         BigDecimal return30Pct, BigDecimal return60Pct) {}
    public record Group(int total, int scored30, int flat30, int correct30, int aiScored30, int aiCorrect30) {}
    public record Execution(String decisionId, String symbol, String orderId, String level, String side, int fills,
                            BigDecimal size, BigDecimal expected, BigDecimal vwap, BigDecimal adverseBps,
                            BigDecimal feeUsdt, Long firstFillLatencyMs, Long lastFillLatencyMs) {}
    public record Trading(int closed, int wins, BigDecimal net, BigDecimal fees, BigDecimal funding,
                          BigDecimal maxDrawdownUsdt) {}
    public record Summary(Instant asOf, boolean truncated, int decisions, List<Sample> samples, Map<String, Group> byGroup,
                          List<Execution> executions, Trading trading, Trading paper, boolean fillsPending) {}
    public record Candle(Instant time, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                         BigDecimal volume, Instant receivedAt, boolean knownAtDecision) {}
    public record Replay(List<Event> events, Map<Long, JsonNode> reports, List<Candle> candles,
                         List<Execution> executions, Sample sample, boolean truncated, boolean fillsPending) {}

    public Summary analyze(String symbol, int limit, Instant now) {
        int n = Math.min(100, Math.max(1, limit));
        boolean pending = relay != null && relay.pending();
        var window = journal.search(null, symbol, null, null, 500);
        var ids = window.stream().map(Event::decisionId).distinct().toList();
        var rows = journal.related(ids.stream().limit(n).toList());
        return summarize(rows, now, window.size() == 500 || ids.size() > n, pending);
    }

    public Replay replay(String id, Instant now) {
        boolean pending = relay != null && relay.pending();
        var rows = journal.related(List.of(id));
        if (rows.isEmpty()) return new Replay(List.of(), Map.of(), List.of(), List.of(), null, false, pending);
        if (rows.size() > 5000) return new Replay(rows.subList(0,500), Map.of(), List.of(), List.of(), null, true, pending);
        var history = rows.stream().filter(e -> !e.at().isAfter(now)).sorted(RECEIPTS).toList();
        var notes = notes(history);
        Event anchor = signal(history);
        boolean directional = anchor != null;
        if (!directional && !history.isEmpty()) anchor = history.get(0);
        List<Candle> chart = List.of();
        Sample sample = null;
        if (anchor != null && anchor.symbol() != null && anchor.observationTime() != null) {
            var data = bars(anchor, 90, now);
            Instant point = anchor.observationTime();
            chart = data.stream().filter(c -> visible(c, now))
                    .map(c -> new Candle(c.getOpenTime(), c.getOpenPrice(), c.getHighPrice(), c.getLowPrice(),
                            c.getClosePrice(), c.getVolume(), c.getValueAvailableAt(), known(c, point))).toList();
            if (directional) sample = sample(anchor, history, notes, data, now);
        }
        return new Replay(history, notes, chart, pending ? List.of() : executions(history), sample, false, pending);
    }

    private Map<Long, JsonNode> notes(List<Event> history) {
        var ids = history.stream().filter(e -> SIGNALS.contains(e.stage())).map(Event::id).toList();
        if (ids.isEmpty()) return Map.of();
        var collected = new LinkedHashMap<Long, JsonNode>();
        for (int i = 0; i < ids.size(); i += 200) {
            var part = ids.subList(i, Math.min(i + 200, ids.size()));
            collected.putAll(reports.forEvents(part));
        }
        return collected;
    }

    Summary summarize(List<Event> rows, Instant now, boolean truncated) {
        return summarize(rows, now, truncated, false);
    }

    private Summary summarize(List<Event> rows, Instant now, boolean truncated, boolean pending) {
        if (rows.size() > 5000)
            return new Summary(now, true, 0, List.of(), Map.of(), List.of(), trading(List.of()), trading(List.of()), pending);
        var events = rows.stream().filter(e -> !e.at().isAfter(now)).sorted(RECEIPTS).toList();
        var decisions = events.stream().collect(Collectors.groupingBy(Event::decisionId, LinkedHashMap::new, Collectors.toList()));
        var notes = notes(events);
        var samples = new ArrayList<Sample>();
        var closed = new ArrayList<Event>();
        var paper = new ArrayList<Event>();
        Map<String, List<Sample>> grouped = new LinkedHashMap<>();
        for (var history : decisions.values()) {
            history.stream().filter(e -> "EXIT".equals(e.stage())).reduce((a,b) -> b).ifPresent(closed::add);
            history.stream().filter(e -> "PAPER_EXIT".equals(e.stage())).reduce((a,b) -> b).ifPresent(paper::add);
            Event entry = signal(history);
            if (entry == null) continue;
            var data = entry.observationTime().plusSeconds(900).isAfter(now) ? List.<MarketCandle1mEntity>of() : bars(entry, 0, now);
            var s = sample(entry, history, notes, data, now);
            samples.add(s);
            for (String group : List.of("ALL", s.stage(), s.side(), s.regime())) {
                grouped.computeIfAbsent(group, k -> new ArrayList<>()).add(s);
            }
            if (s.aiDirection() != null) {
                String group = s.side().equals(s.aiDirection()) ? "AGREE" : "DISSENT";
                grouped.computeIfAbsent(group, k -> new ArrayList<>()).add(s);
            }
        }
        var stats = new LinkedHashMap<String, Group>();
        grouped.forEach((name, group) -> stats.put(name, group(group)));
        samples.sort(Comparator.comparing(Sample::at).reversed());
        return new Summary(now, truncated, decisions.size(), samples, stats, pending ? List.of() : executions(events),
                trading(closed), trading(paper), pending);
    }

    private static Event signal(List<Event> history) {
        return history.stream().filter(e -> SIGNALS.contains(e.stage()) && e.symbol() != null
                && side(e.direction()) != null && e.observationTime() != null
                && reference(e) != null && reference(e).signum() > 0)
                .min(Comparator.comparing(Event::observationTime).thenComparing(RECEIPTS)).orElse(null);
    }

    public static BigDecimal reference(Event e) {
        // The approved order price may be determined later, after book refresh or manual review.
        var signal = e.facts().path("signal");
        if (signal.hasNonNull("price")) return decimal(signal, "price");
        // A later manual approval cannot supply the price of its earlier signal.
        return "HOLD_REVIEW".equals(e.stage()) || e.at().equals(e.observationTime()) ? e.price() : null;
    }

    private List<MarketCandle1mEntity> bars(Event event, int priorMinutes, Instant now) {
        Instant start = event.observationTime().truncatedTo(ChronoUnit.MINUTES);
        Instant end = start.plusSeconds(59 * 60);
        return candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(event.symbol(),
                start.minusSeconds(60L * priorMinutes), end.isAfter(now) ? now : end);
    }

    private static String side(String value) {
        return "long".equalsIgnoreCase(value) ? "LONG" : "short".equalsIgnoreCase(value) ? "SHORT" : null;
    }

    private static Sample sample(Event e, List<Event> history, Map<Long, JsonNode> notes,
                                 List<MarketCandle1mEntity> data, Instant now) {
        String regime = history.stream().map(row -> row.facts().at("/signal/regime").asText(""))
                .filter(value -> Set.of("RANGE", "TREND", "EXTREME", "BREAKOUT").contains(value))
                .findFirst().orElse("UNKNOWN");
        var stages = history.stream().map(Event::stage).collect(Collectors.toSet());
        String stage = stages.contains("HOLD_REVIEW") ? "HOLD_REVIEW" :
                stages.contains("PAPER_ENTRY") || stages.contains("PAPER") ? "PAPER"
                : stages.contains("POSITION_OPEN") || stages.contains("FILL") || stages.contains("EXIT") ? "FILLED"
                : stages.contains("UNKNOWN") ? "UNKNOWN_ORDER"
                : stages.contains("REJECTED") || stages.contains("EXCHANGE_REJECTED") ? "REJECTED" : "UNCONFIRMED";
        Instant at = e.observationTime();
        String ai = null;
        for (var row : history) {
            var report = notes.get(row.id());
            if (report == null || !"VALID".equals(report.at("/ai/status").asText())) continue;
            // Late reports remain readable but cannot score as advance opinions.
            try {
                Instant made = Instant.parse(report.path("generatedAt").asText(""));
                if (made.isBefore(row.at()) || made.isBefore(at) || made.isAfter(now) || made.isAfter(at.plusSeconds(60))) continue;
                ai = side(report.at("/ai/direction").asText(null));
                break;
            } catch (java.time.DateTimeException ignored) { /* undated */ }
        }
        return new Sample(e.decisionId(), e.symbol(), stage, side(e.direction()), regime, ai, at, reference(e),
                horizon(e, data, now, 15), horizon(e, data, now, 30), horizon(e, data, now, 60));
    }

    /** Complete post-signal close sequence only. No nearest substitute for a missing minute. */
    public static BigDecimal horizon(Event e, List<MarketCandle1mEntity> bars, Instant now, int minutes) {
        Instant at = e.observationTime();
        if (at == null || side(e.direction()) == null || minutes < 1) return null;
        BigDecimal price = reference(e);
        Instant end = at.plusSeconds(60L * minutes);
        if (price == null || price.signum() <= 0 || end.isAfter(now)) return null;
        Instant next = at.truncatedTo(ChronoUnit.MINUTES);
        int count = 0;
        for (var bar : bars) {
            if (bar.getOpenTime() == null || bar.getOpenTime().isBefore(next)) continue;
            if (!next.equals(bar.getOpenTime()) || !e.symbol().equals(bar.getSymbol()) || !known(bar, end)
                    || bar.getVolume() == null || bar.getVolume().signum() <= 0) return null;
            if (++count == minutes) {
                BigDecimal change = bar.getClosePrice().subtract(price).movePointRight(2)
                        .divide(price, 6, RoundingMode.HALF_UP);
                return "SHORT".equalsIgnoreCase(e.direction()) ? change.negate() : change;
            }
            next = next.plusSeconds(60);
        }
        return null;
    }

    private static boolean known(MarketCandle1mEntity c, Instant asOf) {
        // Legacy rows without a receipt for their current values are only suitable for hindsight charts.
        return c.getValueAvailableAt() != null && visible(c, asOf);
    }

    private static boolean visible(MarketCandle1mEntity c, Instant asOf) {
        return c.isConfirmed() && c.validOhlcv() && !c.getOpenTime().plusSeconds(60).isAfter(asOf)
                && c.getCreatedAt() != null && !c.getCreatedAt().isAfter(asOf)
                && (c.getValueAvailableAt() == null || !c.getValueAvailableAt().isAfter(asOf));
    }

    private static Group group(List<Sample> rows) {
        int scored = 0, correct = 0, flat = 0, withAi = 0, aiCorrect = 0;
        for (var row : rows) {
            var move = row.return30Pct();
            if (move == null) continue;
            if (move.signum() == 0) { flat++; continue; }
            scored++;
            if (move.signum() > 0) correct++;
            if (row.aiDirection() != null) {
                withAi++;
                if ((move.signum() > 0) == row.aiDirection().equals(row.side())) aiCorrect++;
            }
        }
        return new Group(rows.size(), scored, flat, correct, withAi, aiCorrect);
    }

    private static Instant closeTime(Event event) {
        try {
            var closed = Instant.parse(event.facts().path("closedAt").asText(""));
            return closed.isAfter(event.at()) ? null : closed;
        } catch (java.time.DateTimeException missing) { return null; }
    }

    private static Trading trading(List<Event> closed) {
        var trades = closed.stream().filter(e -> decimal(e.facts(), "netPnl") != null).toList();
        if (trades.isEmpty()) return new Trading(0, 0, null, null, null, null);
        int wins = 0;
        BigDecimal net = BigDecimal.ZERO, peak = BigDecimal.ZERO, drawdown = BigDecimal.ZERO;
        boolean complete = true;
        var outcomes = new TreeMap<Instant,BigDecimal>();
        for (var trade : trades) {
            BigDecimal result = decimal(trade.facts(), "netPnl");
            if (result.signum() > 0) wins++;
            net = net.add(result);
            var closedAt = closeTime(trade);
            if (closedAt == null) complete = false;
            else outcomes.merge(closedAt, result, BigDecimal::add);
        }
        // Group equal exchange timestamps. Ingestion order cannot disambiguate simultaneous outcomes.
        BigDecimal running = BigDecimal.ZERO;
        for (var result : outcomes.values()) {
            running = running.add(result);
            peak = peak.max(running);
            drawdown = drawdown.max(peak.subtract(running));
        }
        return new Trading(trades.size(), wins, net, sum(trades, e -> decimal(e.facts(), "fee")),
                sum(trades, e -> decimal(e.facts(), "funding")), complete ? drawdown : null);
    }

    private record OrderKey(String decision, String symbol, String order, String level, String side) {}

    static List<Execution> executions(List<Event> events) {
        var groups = events.stream().filter(e -> "FILL".equals(e.stage()) && e.price() != null)
                .collect(Collectors.groupingBy(e -> new OrderKey(e.decisionId(), e.symbol(),
                        e.facts().path("exchangeOrderId").asText(), e.facts().path("level").asText(),
                        e.facts().path("side").asText()), LinkedHashMap::new, Collectors.toList()));
        List<Execution> out = new ArrayList<>();
        groups.forEach((key, fills) -> {
            var size = sum(fills, e -> decimal(e.facts(), "size"));
            if (size == null || size.signum() <= 0) return;
            var value = sum(fills, e -> decimal(e.facts(), "size").multiply(e.price()));
            var vwap = value.divide(size, 18, RoundingMode.HALF_UP);
            var expected = decimal(fills.get(0).facts(), "expectedPrice");
            var fee = sum(fills, e -> "USDT".equalsIgnoreCase(e.facts().path("feeCurrency").asText())
                    ? decimal(e.facts(), "fee") : null);
            var delays = fills.stream().map(e -> decimal(e.facts(), "latencyMs")).filter(Objects::nonNull)
                    .map(BigDecimal::longValue).sorted().toList();
            boolean completeTime = delays.size() == fills.size();
            out.add(new Execution(key.decision(), key.symbol(), key.order(), key.level(), key.side(), fills.size(),
                    size, expected, vwap, DecisionJournal.adverseBps(key.side(), expected, vwap), fee,
                    completeTime ? delays.get(0) : null, completeTime ? delays.get(delays.size() - 1) : null));
        });
        return out;
    }

    private static BigDecimal sum(List<Event> events, Function<Event, BigDecimal> read) {
        BigDecimal total = BigDecimal.ZERO;
        for (var e : events) {
            var n = read.apply(e);
            if (n == null) return null;
            total = total.add(n);
        }
        return total;
    }

    private static BigDecimal decimal(JsonNode json, String field) {
        if (!json.hasNonNull(field)) return null;
        try { return new BigDecimal(json.path(field).asText()); }
        catch (NumberFormatException ignored) { return null; }
    }
}

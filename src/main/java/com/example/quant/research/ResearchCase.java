package com.example.quant.research;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.crypto.scout.MarketScout;
import com.example.quant.news.ResearchNewsReader.Article;
import com.example.quant.research.ResearchInputs.Observation;
import com.example.quant.research.ResearchInputs.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Immutable public and derived observations. The raw decision and account fields stop at this boundary. */
public record ResearchCase(String symbol, String stage, String programDirection, String ruleVersion, Instant asOf,
                    ChainCheck chain, Narrative narrative, List<Evidence> evidence, String quality) {
    private static final List<String> METRICS = List.of("spread", "depthChange", "priceChange", "cvd60s",
            "printMultiple", "rvol", "move5m", "oi1h", "funding", "fundingLast");
    private static final Set<String> REGIMES = Set.of("TREND", "RANGE", "BREAKOUT", "EXTREME");
    private static final Set<String> STAGES = Set.of("PREPARED", "PAPER_ENTRY", "PAPER", "HOLD_REVIEW", "REJECTED");

    boolean holding() { return "HOLD_REVIEW".equals(stage); }

    public static boolean eligible(Event e) {
        if (e.stage() == null || !STAGES.contains(e.stage()) || e.symbol() == null
                || !e.symbol().matches("[\\p{L}0-9]{1,24}-USDT-SWAP")
                || !("LONG".equalsIgnoreCase(e.direction()) || "SHORT".equalsIgnoreCase(e.direction()))
                || e.price() == null || e.price().signum() <= 0 || e.at() == null
                || e.facts() == null || !e.facts().isObject() || e.facts().isEmpty()) return false;
        var signal = e.facts().path("signal");
        if (signal.has("symbol") && !e.symbol().equals(signal.path("symbol").asText())) return false;
        if (cutoff(e) == null) return false;
        if ("HOLD_REVIEW".equals(e.stage())) return decimal(e.facts().path("pnlR")) != null;
        if ("REJECTED".equals(e.stage())) return decimal(signal.path("longScore")) != null
                || decimal(signal.path("shortScore")) != null || decimal(signal.path("score")) != null
                || decimal(e.facts().path("score")) != null || decimal(signal.path("price")) != null;
        return true;
    }

    static Instant cutoff(Event event) { return event.observationTime(); }

    static ResearchCase collect(Event event, String venue, Snapshot snapshot, List<Observation> online,
                                List<Article> articles, MarketScout.Frame frame) {
        Instant t = cutoff(event);
        if (t == null) throw new IllegalArgumentException("Invalid observation time");
        var observations = new ArrayList<>(snapshot.chain());
        observations.addAll(online);
        ChainCheck chain = ChainCheck.assess(event.symbol(), t, snapshot.mappings(), observations);
        Narrative narrative = Narrative.assess(event.symbol(), t, articles, snapshot.news());
        var facts = new ArrayList<Evidence>();
        String direction = event.direction().toUpperCase(Locale.ROOT);
        facts.add(program("D1", "direction", direction, t));
        var signal = event.facts().path("signal");
        var price = decimal(signal.path("price"));
        if (price == null && (t.equals(event.at()) || "HOLD_REVIEW".equals(event.stage())))
            price = event.price().stripTrailingZeros().toPlainString();
        if (price != null) facts.add(program("D2", "referencePrice", price, t));
        if ("HOLD_REVIEW".equals(event.stage())) {
            facts.add(program("D6", "pnlR", decimal(event.facts().path("pnlR")), t));
        } else {
            String regime = signal.path("regime").asText("");
            facts.add(program("D3", "regime", REGIMES.contains(regime) ? regime : null, t));
            facts.add(program("D4", "longScore", decimal(signal.path("longScore")), t));
            facts.add(program("D5", "shortScore", decimal(signal.path("shortScore")), t));
            String score = decimal(signal.path("score"));
            if (score == null && t.equals(event.at())) score = decimal(event.facts().path("score"));
            if (score != null) facts.add(program("D7", "score", score, t));
        }
        scout(event, venue, frame, t, facts);
        facts.addAll(chain.fields());
        if (narrative.stories().isEmpty()) facts.add(Evidence.missing("N0", "origin"));
        for (var story : narrative.stories()) {
            String status = "TRUNCATED".equals(narrative.status()) ? "TRUNCATED" : story.status();
            facts.add(new Evidence(story.id(), "news", "OK".equals(status) ? story.sentiment() : null,
                    status, story.source(), story.observedAt(), story.availableAt()));
        }
        String quality = facts.stream().anyMatch(f -> Set.of("CONFLICT", "RETRACTED").contains(f.status()))
                ? "CONFLICT" : facts.stream().allMatch(f -> f.usable() || "NOT_APPLICABLE".equals(f.status()))
                ? "OK" : "PARTIAL";
        return new ResearchCase(event.symbol(), event.stage(), direction, event.version(), t, chain,
                narrative, List.copyOf(facts), quality);
    }

    private static Evidence program(String id, String field, String value, Instant at) {
        if (value == null) return Evidence.missing(id, field);
        return new Evidence(id, field, value, "OK", "DecisionJournal", at, at);
    }

    private static void scout(Event e, String venue, MarketScout.Frame frame, Instant t, List<Evidence> facts) {
        boolean match = frame != null && frame.at() != null && frame.at().isBefore(t)
                && !frame.at().isBefore(t.minusSeconds(600)) && venue.equals(frame.venue())
                && e.scanId() != null && !e.scanId().isBlank() && e.scanId().equals(frame.scanId());
        var signal = match ? frame.bySymbol().get(e.symbol()) : null;
        if (signal == null || signal.metrics() == null) {
            facts.add(Evidence.missing("M0", "scout"));
            return;
        }
        for (int i = 0; i < METRICS.size(); i++) {
            String key = METRICS.get(i);
            String id = "M" + (i + 1);
            var m = signal.metrics().get(key);
            if (m == null || !ResearchInputs.visible(m.observedAt(), m.availableAt(), t)
                    || m.availableAt().isAfter(frame.at()) || m.source() == null
                    || !m.source().matches("OKX/[a-z0-9-]{1,48}")) {
                facts.add(Evidence.missing(id, key));
                continue;
            }
            int ttl = switch (key) {
                case "cvd60s", "printMultiple" -> 60;
                case "spread", "depthChange", "priceChange" -> 120;
                case "funding" -> 300;
                case "oi1h" -> 7200;
                case "fundingLast" -> 32400;
                default -> 600;
            };
            String status = m.observedAt().isBefore(t.minusSeconds(ttl)) ? "STALE"
                    : "TRUNCATED".equals(m.status()) ? "TRUNCATED"
                    : "OK".equals(m.status()) && m.value() != null && m.value().precision() <= 40
                    && m.value().scale() >= -30 && m.value().scale() <= 30 ? "OK" : "MISSING";
            facts.add(new Evidence(id, key, "OK".equals(status) ? m.value().stripTrailingZeros().toPlainString() : null,
                    status, m.source(), m.observedAt(), m.availableAt()));
        }
    }

    private static String decimal(JsonNode n) {
        if (!n.isTextual() && !n.isNumber()) return null;
        try {
            if (n.asText().length() > 50) return null;
            var d = new BigDecimal(n.asText());
            return d.precision() <= 40 && d.scale() >= -30 && d.scale() <= 30 ? d.stripTrailingZeros().toPlainString() : null;
        } catch (NumberFormatException ignored) { return null; }
    }
}

package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class DirectionSignalAuditService {
    private static final Logger log = LoggerFactory.getLogger(DirectionSignalAuditService.class);
    private static final int PAGE_SIZE = 128;
    private static final Duration HISTORY_TIMEOUT = Duration.ofSeconds(3);
    private final DirectionSignalAuditRepository repository;
    private final OkxMarketService market;
    private final boolean enabled;

    public DirectionSignalAuditService(DirectionSignalAuditRepository repository, OkxMarketService market,
                                       @Value("${quant.direction-audit.enabled:true}") boolean enabled) {
        this.repository = repository;
        this.market = market;
        this.enabled = enabled;
    }

    public record Evaluation(Long agentId, String symbol, String candidateDirection, String finalDirection,
                             String skipReason, String setupType, double totalScore, int newsScore,
                             int structureScore, double flowScore, int anchorScore, int regimeScore,
                             BigDecimal aiConfidence, String newsState, BigDecimal entryRefPrice,
                             Instant evaluatedAt) {}

    public enum Receipt { COMMITTED, DISABLED, FAILED }

    public Receipt record(Evaluation evaluation) {
        if (!enabled) return Receipt.DISABLED;
        try {
            repository.saveAndFlush(new DirectionSignalAuditEntity(evaluation));
            return Receipt.COMMITTED;
        } catch (RuntimeException ex) {
            log.warn("Direction audit insert failed for agent {} ({})",
                    evaluation.agentId(), ex.getClass().getSimpleName());
            return Receipt.FAILED;
        }
    }

    @Scheduled(fixedDelay = 300_000)
    public void settleExpired() {
        if (!enabled) return;
        Instant now = Instant.now();
        // Newer windows often cover older windows for the same symbol in the 100-bar response.
        Map<String, CandleSlice> cache = new HashMap<>();
        long beforeId = Long.MAX_VALUE;
        while (true) {
            var page = repository.pendingBefore(beforeId, now, PageRequest.of(0, PAGE_SIZE));
            for (var row : page) {
                beforeId = row.id();
                Instant expiresAt = row.evaluatedAt().plus(row.minutes(), ChronoUnit.MINUTES);
                try {
                    Instant start = firstFullMinute(row.evaluatedAt());
                    Instant end = expiresAt.truncatedTo(ChronoUnit.MINUTES);
                    CandleSlice slice = cache.get(row.symbol());
                    if (slice == null || !slice.covers(start, end)) {
                        slice = loadWindow(row.symbol(), start, end);
                        cache.put(row.symbol(), slice);
                    }
                    var result = measure(row.direction(), row.entryRefPrice(), row.target(), start, end, slice.bars());
                    result.ifPresent(s -> repository.settle(row.id(), s.outcome(), s.mfe(), s.mae(), now));
                } catch (OkxMarketService.HistoryRateLimitedException ex) {
                    log.debug("Direction audit deferred after OKX rate limit");
                    return;
                } catch (RuntimeException ex) {
                    log.warn("Direction audit settlement deferred for id {} ({})", row.id(), ex.getClass().getSimpleName());
                }
            }
            if (page.size() < PAGE_SIZE) return;
        }
    }

    private CandleSlice loadWindow(String symbol, Instant start, Instant end) {
        var bars = new ArrayList<ContractCandle>();
        Instant cursor = end;
        while (cursor.isAfter(start)) {
            var page = market.historicalCandlesBefore(symbol, "1m", cursor, HISTORY_TIMEOUT);
            Instant earliest = cursor;
            for (var candle : page) {
                if (candle != null && candle.timestamp() != null && candle.timestamp().isBefore(cursor)) {
                    bars.add(candle);
                    if (candle.timestamp().isBefore(earliest)) earliest = candle.timestamp();
                }
            }
            if (cursor.equals(earliest)) break;
            cursor = earliest;
        }
        return new CandleSlice(cursor, end, bars);
    }

    private record CandleSlice(Instant start, Instant end, List<ContractCandle> bars) {
        boolean covers(Instant from, Instant to) {
            return !from.isBefore(start) && !to.isAfter(end);
        }
    }

    static Instant firstFullMinute(Instant evaluatedAt) {
        Instant minute = evaluatedAt.truncatedTo(ChronoUnit.MINUTES);
        return minute.isBefore(evaluatedAt) ? minute.plusSeconds(60) : minute;
    }

    record Settlement(String outcome, BigDecimal mfe, BigDecimal mae) {}

    static Optional<Settlement> measure(String side, BigDecimal entry, BigDecimal target,
                                        Instant start, Instant end, List<ContractCandle> bars) {
        if (!("LONG".equals(side) || "SHORT".equals(side)) || entry == null || entry.signum() <= 0
                || target == null || target.signum() <= 0 || !start.isBefore(end)) return Optional.empty();
        var byTime = new HashMap<Instant, ContractCandle>();
        for (var bar : bars) {
            if (bar == null || bar.timestamp() == null
                    || bar.timestamp().isBefore(start) || !bar.timestamp().isBefore(end)) continue;
            var previous = byTime.putIfAbsent(bar.timestamp(), bar);
            if (previous != null && !previous.equals(bar)) return Optional.empty();
        }

        boolean isLong = "LONG".equals(side);
        BigDecimal delta = entry.multiply(target);
        BigDecimal mfe = BigDecimal.ZERO;
        BigDecimal mae = BigDecimal.ZERO;
        String firstTouch = null;
        for (Instant time = start; time.isBefore(end); time = time.plusSeconds(60)) {
            var candle = byTime.get(time);
            if (candle == null || candle.high() == null || candle.low() == null
                    || candle.low().signum() <= 0 || candle.high().compareTo(candle.low()) < 0) return Optional.empty();
            BigDecimal up = candle.high().subtract(entry);
            BigDecimal down = entry.subtract(candle.low());
            BigDecimal favorable = isLong ? up : down;
            BigDecimal adverse = isLong ? down : up;
            mfe = mfe.max(favorable);
            mae = mae.max(adverse);
            if (firstTouch == null) {
                boolean win = favorable.compareTo(delta) >= 0;
                boolean loss = adverse.compareTo(delta) >= 0;
                if (win && loss) return Optional.empty();
                if (win) firstTouch = "WIN";
                if (loss) firstTouch = "LOSS";
            }
        }
        return Optional.of(new Settlement(firstTouch == null ? "TIMEOUT" : firstTouch,
                mfe.divide(entry, 10, RoundingMode.HALF_UP), mae.divide(entry, 10, RoundingMode.HALF_UP)));
    }

    public record Counts(long pending, long wins, long losses, long timeouts) {
        public long getSamples() { return pending + wins + losses + timeouts; }
        public long getWinRateDenominator() { return wins + losses; }
        public BigDecimal getWinRatePct() {
            if (getWinRateDenominator() == 0) return null;
            return BigDecimal.valueOf(wins).movePointRight(2)
                    .divide(BigDecimal.valueOf(getWinRateDenominator()), 2, RoundingMode.HALF_UP);
        }
        Counts add(String outcome, long n) {
            return switch (outcome) {
                case "WIN" -> new Counts(pending, wins + n, losses, timeouts);
                case "LOSS" -> new Counts(pending, wins, losses + n, timeouts);
                case "TIMEOUT" -> new Counts(pending, wins, losses, timeouts + n);
                case "PENDING" -> new Counts(pending + n, wins, losses, timeouts);
                default -> throw new IllegalStateException("Unknown direction audit outcome " + outcome);
            };
        }
    }

    public record Report(Instant since, Instant until, String symbol, Counts total,
                         Map<String, Counts> byDecision, Map<String, Counts> bySetupType,
                         Map<String, Counts> byScoreBucket, Map<String, Counts> byNewsState) {}

    public Report stats(String userName, int hours, String symbol) {
        if (userName == null || userName.isBlank() || hours < 1) throw new IllegalArgumentException("Invalid audit scope");
        Instant until = Instant.now();
        Instant since = until.minus(hours, ChronoUnit.HOURS);
        String instrument = symbol == null || symbol.isBlank() ? null : symbol.trim().toUpperCase(Locale.ROOT);
        Counts empty = new Counts(0, 0, 0, 0);
        Counts total = empty;
        Map<String, Counts> decisions = new LinkedHashMap<>();
        Map<String, Counts> setups = new LinkedHashMap<>();
        Map<String, Counts> buckets = new LinkedHashMap<>();
        Map<String, Counts> news = new LinkedHashMap<>();
        for (String key : List.of("ALLOWED", "BLOCKED")) decisions.put(key, empty);
        for (String key : List.of("<80", "80-84", "85-89", "90+")) buckets.put(key, empty);
        for (var r : repository.counts(userName, since, until, instrument)) {
            total = total.add(r.getOutcome(), r.getSamples());
            add(decisions, "SKIP".equals(r.getFinalDirection()) ? "BLOCKED" : "ALLOWED", r);
            add(setups, r.getSetupType(), r);
            add(buckets, scoreBucket(r.getTotalScore()), r);
            add(news, r.getNewsState(), r);
        }
        return new Report(since, until, instrument, total, decisions, setups, buckets, news);
    }

    private static void add(Map<String, Counts> groups, String key, DirectionSignalAuditRepository.GroupCount row) {
        groups.compute(key == null ? "UNKNOWN" : key,
                (k, v) -> (v == null ? new Counts(0, 0, 0, 0) : v).add(row.getOutcome(), row.getSamples()));
    }

    private static String scoreBucket(BigDecimal score) {
        if (score.compareTo(BigDecimal.valueOf(80)) < 0) return "<80";
        if (score.compareTo(BigDecimal.valueOf(85)) < 0) return "80-84";
        if (score.compareTo(BigDecimal.valueOf(90)) < 0) return "85-89";
        return "90+";
    }
}

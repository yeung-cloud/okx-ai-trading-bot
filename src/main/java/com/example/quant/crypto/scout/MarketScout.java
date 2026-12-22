package com.example.quant.crypto.scout;

import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.FilterResult;
import com.example.quant.crypto.provider.dto.FundingHistorySnapshot;
import com.example.quant.crypto.selection.ProgramDirectionScores;
import com.example.quant.crypto.selection.V2SelectionScoreResult;
import com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Public market observations only. No account, watch list, position or order information belongs here. */
@Service
public class MarketScout implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MarketScout.class);
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String venue;
    private final OkxRealtimeMarketWebSocketClient ws;
    private final ExecutorService writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), r -> {
                var t = new Thread(r, "market-scout-writer");
                t.setDaemon(true);
                return t;
            });
    // A slow public snapshot must neither accumulate a queue nor block the scan/protection scheduler.
    private final ExecutorService observer = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> {
                var t = new Thread(r, "market-scout-public");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardPolicy());
    @Value("${quant.research.scout-enabled:true}")
    private boolean enabled = true;
    private int cursor;
    private final Map<String,Instant> followUntil = new LinkedHashMap<>();
    private Instant lastWatch = Instant.EPOCH;
    private volatile Frame previous;

    public MarketScout(JdbcTemplate db, TradingProperties trading, ObjectMapper json,
                       OkxRealtimeMarketWebSocketClient ws) {
        this.db = db;
        this.venue = trading.mode().name();
        this.json = json;
        this.ws = ws;
    }

    public record Rate(BigDecimal value, Instant observedAt, Instant receivedAt) {}
    /** Populated by one scanner round. Late futures can only modify their own round's funding map. */
    public record Inputs(Map<String, Instant> tickerTimes, Set<String> eligible, Map<String, Rate> funding) {
        public Inputs() { this(new LinkedHashMap<>(), new TreeSet<>(), new ConcurrentHashMap<>()); }
    }
    public record Assessment(ContractCandidate candidate, String stage, List<String> reasons,
                             V2SelectionScoreResult score, Integer rank) {}
    public record Metric(BigDecimal value, String unit, String source, Instant observedAt,
                         Instant availableAt, String status) {
        private boolean valid() { return "OK".equals(status); }
    }
    public record Signal(String symbol, String stage, List<String> reasons, FilterResult rejection,
                         String alertId, List<String> alerts, Map<String, Metric> metrics,
                         ProgramDirectionScores direction, String structure, String action, Integer rank,
                         V2SelectionScoreResult score, String btc, String eth) {}
    public record Frame(String scanId, String venue, Instant at, String status, String version,
                        List<Signal> signals) {
        public Map<String, Signal> bySymbol() {
            var map = new LinkedHashMap<String, Signal>();
            for (Signal row : signals) map.put(row.symbol(), row);
            return map;
        }
    }
    public record Summary(String scanId, Instant at, String status, int coverage, int alerts) {}

    public void observe(Runnable publicSnapshot) {
        if (enabled) observer.execute(() -> {
            try {
                publicSnapshot.run();
            } catch (RuntimeException ex) {
                LOG.warn("Scout observation unavailable cause={}", ex.getClass().getSimpleName());
            }
        });
    }

    /** Resolve all timestamps and tape samples at the decision boundary. Only compression/IO is deferred. */
    public synchronized void capture(String scan, Instant at, String status, FilterOutcome outcome,
                        Inputs inputs, Set<String> attempted, Map<String, Assessment> analysis) {
        if (!enabled) return;
        try {
            var frame = build(scan, at, status, outcome, inputs, attempted, analysis);
            if (previous == null || frame.at().isAfter(previous.at())) previous = frame;
            var sample = rotate(outcome.passed().stream().map(FilterContext::instId).toList());
            writer.execute(() -> {
                try {
                    ws.setScoutSymbols(sample);
                    ws.setScoutCandleSymbols(watch(frame));
                } catch (RuntimeException ex) {
                    LOG.warn("Scout subscriptions unavailable cause={}", ex.getClass().getSimpleName());
                }
                try {
                    insert(frame);
                } catch (RuntimeException ex) {
                    LOG.warn("Scout archive failed scan={} cause={}", scan, ex.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException ex) {
            LOG.warn("Scout capture failed scan={} cause={}", scan, ex.getClass().getSimpleName());
        }
    }

    /** A separate public candle watch outlives rotation of the much heavier trade tape.
     * Keep ranked observations long enough to measure T+60. No private positions or bindings
     * select these symbols. Gaps stay unknown when the budget is exhausted. */
    synchronized Set<String> watch(Frame frame) {
        if (frame.at().isBefore(lastWatch)) return Set.copyOf(followUntil.keySet());
        lastWatch = frame.at();
        var next = new LinkedHashMap<String,Instant>();
        var until = frame.at().plusSeconds(65 * 60);
        var symbols = frame.bySymbol();
        for (var base : List.of("BTC-USDT-SWAP","ETH-USDT-SWAP"))
            if (symbols.containsKey(base)) next.put(base,until);
        var focused = frame.signals().stream().filter(s -> s.rank() != null && s.rejection() == null).toList();
        for (var row : focused) {
            if (next.size() >= OkxRealtimeMarketWebSocketClient.SCOUT_BAR_LIMIT) break;
            if ("CANDIDATE".equals(row.stage()) || "RESERVE".equals(row.stage()))
                next.put(row.symbol(),until);
        }
        for (var prior : followUntil.entrySet()) {
            if (next.size() >= OkxRealtimeMarketWebSocketClient.SCOUT_BAR_LIMIT) break;
            if (prior.getValue().isAfter(frame.at())) next.putIfAbsent(prior.getKey(),prior.getValue());
        }
        for (var row : focused) {
            if (next.size() >= OkxRealtimeMarketWebSocketClient.SCOUT_BAR_LIMIT) break;
            next.putIfAbsent(row.symbol(),until);
        }
        followUntil.clear();
        followUntil.putAll(next);
        return Set.copyOf(next.keySet());
    }

    synchronized Set<String> rotate(List<String> eligible) {
        var selected = new LinkedHashSet<String>();
        var others = new TreeSet<>(eligible);
        for (String base : List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP")) {
            if (others.remove(base)) selected.add(base);
        }
        List<String> pool = List.copyOf(others);
        int take = Math.min(12 - selected.size(), pool.size());
        for (int i = 0; i < take; i++) selected.add(pool.get((cursor + i) % pool.size()));
        cursor = pool.isEmpty() ? 0 : (cursor + take) % pool.size();
        return Set.copyOf(selected);
    }

    Frame build(String scan, Instant at, String status, FilterOutcome outcome, Map<String, Instant> tickerTimes,
                Set<String> attempted, Map<String, Assessment> analysis) {
        return build(scan, at, status, outcome, new Inputs(tickerTimes, Set.of(), Map.of()), attempted, analysis);
    }

    Frame build(String scan, Instant at, String status, FilterOutcome outcome, Inputs inputs,
                Set<String> attempted, Map<String, Assessment> analysis) {
        var bySymbol = new LinkedHashMap<String, FilterContext>();
        var rejected = new HashMap<String, FilterResult>();
        outcome.passed().forEach(c -> bySymbol.put(c.instId(), c));
        for (var rejection : outcome.rejected()) {
            var c = rejection.context();
            bySymbol.put(c.instId(), c);
            rejected.put(c.instId(), publicRejection(rejection.rejection()));
        }
        // Metadata describes the universe even when a ticker was absent or its turnover could not be converted.
        // These synthetic rows are private to the archive and never enter the trading filters or the tape rotation.
        var missing = new HashSet<>(inputs.eligible());
        missing.removeAll(bySymbol.keySet());
        for (var id : missing) {
            bySymbol.put(id, new FilterContext(id, id.split("-", 2)[0], null, null, null, null, null, null, null));
        }
        var prior = previous;
        Map<String, Signal> last = prior != null && prior.at().isBefore(at) && !prior.at().isBefore(at.minusSeconds(600))
                ? prior.bySymbol() : Map.of();
        var signals = new ArrayList<Signal>(bySymbol.size());
        for (var row : bySymbol.values()) {
            String symbol = row.instId();
            var reject = rejected.get(symbol);
            var deep = analysis.get(symbol);
            var candidate = deep == null ? null : deep.candidate();
            String stage = missing.contains(symbol) ? "MISSING" : reject != null ? "REJECTED"
                    : "MARKET_ONLY".equals(status) ? "MARKET_ONLY" : !"COMPLETED".equals(status) ? "TIMEOUT"
                    : deep != null ? deep.stage() : attempted.contains(symbol) ? "DEEP_FAILED" : "ROTATING";
            List<String> reasons = missing.contains(symbol) ? List.of("NO_VALID_TICKER")
                    : reject != null ? List.of(Objects.toString(reject.reason(), reject.filterName()))
                    : !"COMPLETED".equals(status) ? List.of(status) : deep == null ? List.of(stage) : deep.reasons();
            var metrics = new LinkedHashMap<String, Metric>();
            var alerts = new LinkedHashSet<String>();
            Instant tick = inputs.tickerTimes().get(symbol);
            metrics.put("price", metric(row.lastPrice(), "USDT", "OKX/tickers", tick, at, at, 120));
            metrics.put("turnover24h", metric(row.volume24hUsd(), "USDT", "OKX/tickers", tick, at, at, 120));
            var book = outcome.books().get(symbol);
            var bookTime = book == null ? tick : book.createdAt();
            metrics.put("spread", metric(book == null ? row.spreadBps() : book.spreadBps(), "bps",
                    book == null ? "OKX/tickers" : "OKX/books", bookTime, at, at, 120));
            metrics.put("bidDepth", metric(book == null ? null : book.bidDepthUsdt(), "USDT", "OKX/books",
                    bookTime, at, at, 120));
            metrics.put("askDepth", metric(book == null ? null : book.askDepthUsdt(), "USDT", "OKX/books",
                    bookTime, at, at, 120));
            var depth = metric(book == null ? row.availableDepthUsdt() : book.availableDepthUsdt(), "USDT",
                    "OKX/books", bookTime, at, at, 120);
            metrics.put("depth", depth);
            if (last.containsKey(symbol)) {
                var before = last.get(symbol).metrics();
                var drop = change(depth, before.get("depth"));
                var price = change(metrics.get("price"), before.get("price"));
                metrics.put("depthChange", metric(drop, "%", "OKX/books", bookTime, at, at, 120));
                metrics.put("priceChange", metric(price, "%", "OKX/tickers", tick, at, at, 120));
                if (drop != null && drop.compareTo(BigDecimal.valueOf(-35)) <= 0) alerts.add("DEPTH_DROP");
                if (price != null && price.abs().compareTo(BigDecimal.ONE) >= 0) alerts.add("PRICE_JUMP");
            }
            if (exceeds(metrics.get("spread"), "10")) alerts.add("WIDE_SPREAD");
            String print = tape(symbol, at, metrics, alerts);
            derivatives(symbol, candidate, inputs.funding().get(symbol), at, metrics, alerts);
            var scores = ProgramDirectionScores.evaluate(candidate, at);
            String structure = candidate == null || candidate.klineAnalysis() == null ? null : candidate.klineAnalysis().structure();
            String id = venue + "/" + symbol + "/" + (print != null ? "trade/" + print
                    : "minute/" + Math.floorDiv(at.getEpochSecond(), 60));
            signals.add(new Signal(symbol, stage, reasons, reject, id, List.copyOf(alerts), metrics, scores,
                    structure, candidate == null ? null : candidate.action(), deep == null ? null : deep.rank(),
                    deep == null ? null : deep.score(), candidate == null ? null : Objects.toString(candidate.btcTrend(), null),
                    candidate == null ? null : Objects.toString(candidate.ethTrend(), null)));
        }
        signals.sort(Comparator.comparing(Signal::rank, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(s -> -s.alerts().size()).thenComparing(Signal::symbol));
        return new Frame(scan, venue, at, status, "scout-v1", List.copyOf(signals));
    }

    private static final Set<String> PUBLIC_FILTERS = Set.of(
            "market_cap", "circulation", "volume_mcap", "price_range", "liquidity", "spread");
    private static final Set<String> PUBLIC_FAILURES = Set.of(
            "CIRCULATION_TOO_LOW", "CIRCULATION_MISSING", "CIRCULATION_UNAVAILABLE", "CIRCULATION_TIMEOUT",
            "CIRCULATION_STALE", "VOLUME_MCAP_TOO_LOW", "VOLUME_MCAP_MCAP_MISSING",
            "VOLUME_MCAP_MCAP_UNAVAILABLE", "VOLUME_MCAP_MCAP_TIMEOUT", "VOLUME_MCAP_MCAP_STALE",
            "VOLUME_MCAP_VOLUME_MISSING", "SPREAD_TOO_WIDE", "DEPTH_TOO_LOW", "PRICE_RANGE_TOO_HIGH",
            "MARKET_CAP_TOO_LOW", "MARKET_CAP_UNAVAILABLE", "MARKET_CAP_STALE", "MARKET_CAP_MISSING",
            "MARKET_CAP_TIMEOUT");

    private static FilterResult publicRejection(FilterResult result) {
        // Upstream failures are diagnostics. Only stable rule codes and typed values belong in the public archive.
        String name = Objects.toString(result.filterName(), "");
        String reason = Objects.toString(result.reason(), "");
        if ("order_book".equals(name)) {
            if (!reason.matches("(spread_bps_above_|depth_usdt_below_)[0-9]{1,20}([.][0-9]{1,18})?"))
                reason = "BOOK_UNAVAILABLE";
            return FilterResult.reject(name, reason);
        }
        if (!PUBLIC_FILTERS.contains(name)) return FilterResult.reject("universe", "FILTER_EXCEPTION");
        if (!PUBLIC_FAILURES.contains(reason)) return FilterResult.reject(name, "FILTER_EXCEPTION");
        return FilterResult.reject(name, reason,
                result.actualValue() instanceof BigDecimal value ? value : null,
                result.threshold() instanceof BigDecimal limit ? limit : null, result.dataQuality());
    }

    private static BigDecimal change(Metric current, Metric prior) {
        if (!current.valid() || prior == null || !prior.valid() || prior.value().signum() <= 0
                || !current.observedAt().isAfter(prior.observedAt())) return null;
        return current.value().subtract(prior.value()).movePointRight(2).divide(prior.value(), 6, RoundingMode.HALF_UP);
    }

    private String tape(String symbol, Instant at, Map<String, Metric> metrics, Set<String> alerts) {
        var flow = ws.scoutFlow(symbol, at);
        var time = flow == null ? null : flow.lastAt();
        var delta = metric(flow == null ? null : flow.deltaContracts(), "contracts", "OKX/trades", time, at, at, 60);
        if (flow != null && flow.truncated() && delta.valid()) {
            delta = new Metric(delta.value(), delta.unit(), delta.source(), time, at, "TRUNCATED");
        }
        metrics.put("cvd60s", delta);
        metrics.put("samples", metric(flow == null ? null : BigDecimal.valueOf(flow.count()), "prints",
                "OKX/trades", time, at, at, 60));
        var largest = metric(flow == null ? null : flow.largestContracts(), "contracts", "OKX/trades",
                flow == null ? null : flow.largestAt(), at, at, 60);
        metrics.put("largest", largest);
        if (flow == null || !delta.valid() || !largest.valid() || flow.count() < 20) return null;
        BigDecimal volume = flow.buys().add(flow.sells());
        if (volume.signum() <= 0) return null;
        var multiple = flow.largestContracts().multiply(BigDecimal.valueOf(flow.count()))
                .divide(volume, 4, RoundingMode.HALF_UP);
        metrics.put("printMultiple", metric(multiple, "x", "OKX/trades", flow.largestAt(), at, at, 60));
        if (flow.deltaContracts().abs().compareTo(volume.multiply(new BigDecimal("0.6"))) >= 0)
            alerts.add("FLOW_IMBALANCE");
        if (flow.largestId() == null || flow.largestId().isBlank() || multiple.compareTo(BigDecimal.TEN) < 0)
            return null;
        alerts.add("buy".equalsIgnoreCase(flow.largestSide()) ? "LARGE_PRINT_BUY" : "LARGE_PRINT_SELL");
        return flow.largestId();
    }

    private static void derivatives(String symbol, ContractCandidate c, Rate rate, Instant at,
                                    Map<String, Metric> metrics, Set<String> alerts) {
        var time = c == null ? null : c.createdAt();
        var candle = c == null || c.klineAnalysis() == null ? null : c.klineAnalysis().decisionCandleTimestamp();
        var closed = candle == null ? null : candle.plusSeconds(300);
        metrics.put("rvol", metric(c == null ? null : c.volumeSpikeRatio(), "x", "OKX/candles", closed, time, at, 600));
        metrics.put("move5m", metric(c == null ? null : c.changePercent5m(), "%", "OKX/candles", closed, time, at, 600));
        var oi = c == null ? null : c.openInterestHistory();
        metrics.put("oi1h", metric(oi == null || !symbol.equals(oi.instId()) ? null : oi.oiChange1h(), "ratio", "OKX/open-interest-history",
                oi == null ? null : oi.snapshotAt(), oi == null ? null : oi.fetchedAt(), at, 7200));
        var fund = c == null ? null : c.fundingHistory();
        metrics.put("funding", metric(rate == null ? null : rate.value(), "ratio", "OKX/funding-rate",
                rate == null ? null : rate.observedAt(), rate == null ? null : rate.receivedAt(), at, 300));
        // snapshotAt refers to the latest settlement. The oldest of three rates has no guaranteed 24h offset.
        boolean reliable = fund != null && symbol.equals(fund.instId())
                && fund.dataQuality() == FundingHistorySnapshot.DataQuality.FRESH;
        metrics.put("fundingLast", metric(reliable ? fund.currentRate() : null, "ratio", "OKX/funding-rate-history",
                fund == null ? null : fund.snapshotAt(), fund == null ? null : fund.fetchedAt(), at, 32400));
        if (exceeds(metrics.get("rvol"), "2")) alerts.add("VOLUME_SPIKE");
        if (exceeds(metrics.get("move5m"), "1")) alerts.add("MOVE_5M");
        if (exceeds(metrics.get("oi1h"), "0.05")) alerts.add("OI_JUMP");
        if (exceeds(metrics.get("funding"), "0.001")) alerts.add("FUNDING_EXTREME");
    }

    private static boolean exceeds(Metric m, String threshold) {
        return m.valid() && m.value().abs().compareTo(new BigDecimal(threshold)) >= 0;
    }

    private static Metric metric(BigDecimal value, String unit, String source, Instant sourceAt,
                                 Instant availableAt, Instant at, long ttl) {
        String status = value == null || sourceAt == null || availableAt == null ? "MISSING"
                : sourceAt.isAfter(availableAt) || availableAt.isAfter(at) ? "FUTURE"
                : sourceAt.isBefore(at.minusSeconds(ttl)) ? "STALE" : "OK";
        return new Metric("OK".equals(status) ? value : null, unit, source, sourceAt, availableAt, status);
    }

    void insert(Frame frame) {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            json.writeValue(gzip, frame);
        } catch (IOException ex) {
            throw new IllegalStateException("scout serialization failed", ex);
        }
        try {
            db.update("""
                    INSERT INTO quant_scout_snapshot(venue, scan_id, observed_at, scan_status, coverage, alert_count, payload)
                    VALUES(?,?,?,?,?,?,?)
                    """, venue, frame.scanId(), Timestamp.from(frame.at()), frame.status(), frame.signals().size(),
                    frame.signals().stream().filter(s -> !s.alerts().isEmpty()).count(), out.toByteArray());
        } catch (DuplicateKeyException duplicate) {
            // Retry of an already archived scan. The first point-in-time record is immutable.
        }
    }

    public List<Summary> recent(int limit) {
        return db.query("""
                SELECT scan_id, observed_at, scan_status, coverage, alert_count FROM quant_scout_snapshot
                WHERE venue=? ORDER BY observed_at DESC, id DESC LIMIT ?
                """, (rs, n) -> new Summary(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                rs.getInt(4), rs.getInt(5)), venue, Math.max(1, Math.min(limit, 100)));
    }

    public Frame frame(String scanId) {
        // A completed scan is observable before its background archive transaction commits.
        Frame cached = previous;
        if (scanId != null && cached != null && scanId.equals(cached.scanId())) return cached;
        String sql = "SELECT payload FROM quant_scout_snapshot WHERE venue=?"
                + (scanId == null ? "" : " AND scan_id=?") + " ORDER BY observed_at DESC, id DESC LIMIT 1";
        Object[] args = scanId == null ? new Object[]{venue} : new Object[]{venue, scanId};
        return db.query(sql, (rs, n) -> decode(rs.getBytes(1)), args).stream().findFirst().orElse(null);
    }

    private Frame decode(byte[] payload) {
        try (var input = new GZIPInputStream(new ByteArrayInputStream(payload))) {
            var data = input.readNBytes(MAX_FRAME_BYTES + 1);
            if (data.length > MAX_FRAME_BYTES) throw new IOException("oversized scout frame");
            return json.readValue(data, Frame.class);
        } catch (IOException ex) {
            throw new IllegalStateException("invalid scout frame", ex);
        }
    }

    @PreDestroy
    @Override public void close() {
        observer.shutdownNow();
        writer.shutdown();
    }
}

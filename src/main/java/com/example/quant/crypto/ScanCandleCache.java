package com.example.quant.crypto;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.latency.ExecutionPulse;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/** Public scanner windows only. Live price, final risk checks, backfill and replay bypass this cache. */
@Component
final class ScanCandleCache {
    private static final int LIMIT = 512;
    private static final Duration MAX_AGE = Duration.ofMinutes(5);
    private final OkxMarketService market;
    private final ExecutionPulse pulse;
    private final String venue;
    private final AtomicLong versions = new AtomicLong();
    private final LinkedHashMap<Key, Window> windows = new LinkedHashMap<>(64, 0.75f, true);

    private record Key(String exchange, String source, String venue, Optional<String> owner, boolean bound,
                       String symbol, String bar, int count) {}
    private record Window(Instant lastClose, Instant receivedAt, Instant updatedAt, long receivedNanos,
                          long version, long marketEpoch, Instant expiresAt, List<ContractCandle> closed) {
        boolean fresh(OkxRestClient.TimeRange time, long epoch) {
            long elapsed = System.nanoTime() - receivedNanos;
            return time != null && epoch == marketEpoch && elapsed >= 0 && elapsed < MAX_AGE.toNanos()
                    && !time.earliest().isBefore(lastClose) && time.latest().isBefore(expiresAt)
                    && !time.latest().isBefore(time.earliest());
        }
    }

    ScanCandleCache(OkxMarketService market, TradingProperties trading, ExecutionPulse pulse) {
        this.market = market;
        this.pulse = pulse;
        this.venue = trading.mode().name();
    }

    List<ContractCandle> candles(String symbol, String bar, int limit, Duration timeout) {
        int interval = seconds(bar);
        if (interval == 0 || limit < 2 || limit > 300 || !pulse.trusted(symbol))
            return market.candles(symbol, bar, limit, timeout);

        Key key = new Key("OKX", "REST_CANDLES", venue, AuthUserContext.currentUsername(),
                AuthUserContext.requiresBoundOkxAccount(), symbol, bar, limit);
        long epoch = pulse.marketVersion(symbol);
        Window prior;
        synchronized (windows) { prior = windows.get(key); }
        if (prior != null && prior.fresh(market.marketTimeWindow(), epoch)
                && pulse.trusted(symbol) && pulse.marketVersion(symbol) == epoch) {
            pulse.count("scan_candles_hit");
            return prior.closed();
        }

        if (prior != null) {
            synchronized (windows) { windows.remove(key, prior); }
        }
        pulse.count("scan_candles_fetch");
        long version = versions.incrementAndGet();
        JsonNode root = market.requestCandles(symbol, bar, limit, timeout);
        Instant received = Instant.now();
        long receivedNanos = System.nanoTime();
        var rows = OkxMarketService.confirmedCandles(root);
        var time = market.marketTimeWindow();
        if (time == null || !pulse.trusted(symbol) || pulse.marketVersion(symbol) != epoch) return rows;
        Instant lastClose = boundary(time.earliest(), interval);
        Instant expires = lastClose.plusSeconds(interval);
        if (!time.latest().isBefore(expires) || !complete(root, rows, limit, lastClose, interval)) {
            pulse.count("scan_candles_unverified");
            return rows;
        }
        Instant deadline = time.earliest().plus(MAX_AGE);
        var value = new Window(lastClose, received, Instant.now(), receivedNanos, version, epoch,
                deadline.isBefore(expires) ? deadline : expires, List.copyOf(rows));
        synchronized (windows) {
            Window current = windows.get(key);
            if (current == null || current.version() < version && !current.lastClose().isAfter(lastClose)) {
                windows.put(key, value);
                if (windows.size() > LIMIT) windows.remove(windows.keySet().iterator().next());
            }
        }
        return value.closed();
    }

    private static int seconds(String bar) {
        return switch (bar) {
            case "5m" -> 300;
            case "1H" -> 3600;
            case "4H" -> 14400;
            case "1D" -> 86400;
            default -> 0;
        };
    }

    private static Instant boundary(Instant time, int interval) {
        // OKX 1D, unlike 1Dutc, opens at UTC+8. The other periods divide eight hours exactly.
        long offset = 8L * 3600;
        return Instant.ofEpochSecond(Math.floorDiv(time.getEpochSecond() + offset, interval) * interval - offset);
    }

    static boolean complete(JsonNode root, List<ContractCandle> rows, int limit, Instant end, int interval) {
        var data = root.path("data");
        if (!"0".equals(root.path("code").asText()) || data.size() != limit || rows.size() != limit - 1
                || !"0".equals(data.path(0).path(8).asText())
                || data.path(0).path(0).asLong(-1L) != end.toEpochMilli()) return false;
        for (int i = rows.size() - 1; i >= 0; i--) {
            ContractCandle row = rows.get(i);
            end = end.minusSeconds(interval);
            if (data.path(rows.size() - i).path(5).asText("").isBlank()
                    || !end.equals(row.timestamp()) || row.low().signum() <= 0 || row.volume().signum() < 0
                    || row.high().compareTo(row.open().max(row.close())) < 0
                    || row.low().compareTo(row.open().min(row.close())) > 0) return false;
        }
        return true;
    }
}

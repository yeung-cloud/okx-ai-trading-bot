package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;

import static com.example.quant.research.shadow.flow.FlowFeedTest.*;
import static com.example.quant.research.shadow.flow.FlowWindowTest.*;
import static org.assertj.core.api.Assertions.*;

/** Offline synthetic sample. Timings cover row JSON parsing + updates, and batch sealing separately. */
class FlowPerformanceTest {
    private static final int WARMUP = 36;
    private static final int MEASURE = 120;
    private static final int COUNT = FlowCatalog.SLOTS;
    private final long[] events = new long[COUNT * (MEASURE * 20 + MEASURE / 3 + MEASURE / 60)];
    private final long[] seals = new long[MEASURE];
    private int index;

    @Test void incrementalFeaturesAndTwentyFourSymbolPublicationStayWithinBudget() throws Exception {
        var history = new FlowHistory();
        var windows = new FlowWindow[COUNT];
        var symbols = new String[COUNT];
        for (int i = 0; i < COUNT; i++) {
            symbols[i] = "S" + i + "-USDT-SWAP";
            windows[i] = new FlowWindow(symbols[i], "DEMO", T, history::publish);
        }
        for (int second = 0; second < WARMUP + MEASURE; second++) {
            boolean measure = second >= WARMUP;
            for (int part = 0; part < 10; part++) {
                int seq = 10 * second + part;
                Instant stamp = T.plusMillis(100L * seq + 20);
                Instant receipt = stamp.plusMillis(4);
                String book = book(seq, stamp, 100 + seq % 37);
                String trade = trade(seq, stamp, seq % 3 == 0 ? "sell" : "buy", 5 + seq % 13);
                String oi = "{\"oi\":\"127.5\",\"ts\":\"" + stamp.toEpochMilli() + "\"}";
                String rate = "{\"fundingRate\":\"0.00012\",\"fundingTime\":\""
                        + T.plusSeconds(3600).toEpochMilli() + "\",\"ts\":\"" + stamp.toEpochMilli() + "\"}";
                for (int i = 0; i < COUNT; i++) {
                    update(windows[i], symbols[i], "books5", book, receipt, measure);
                    update(windows[i], symbols[i], "trades", trade.replace(BTC, symbols[i]), receipt, measure);
                    if (seq % 30 == 0) update(windows[i], symbols[i], "open-interest", oi, receipt, measure);
                    if (seq % 600 == 0) update(windows[i], symbols[i], "funding-rate", rate, receipt, measure);
                }
            }
            Instant cutoff = T.plusSeconds(second + 1);
            long start = System.nanoTime();
            for (var window : windows) window.advance(cutoff);
            history.expire(cutoff);
            if (measure) seals[second - WARMUP] = System.nanoTime() - start;
        }
        assertThat(index).isEqualTo(events.length);
        for (String symbol : symbols) {
            var last = history.before(symbol, T.plusSeconds(WARMUP + MEASURE));
            assertThat(last.status()).isEqualTo("OK");
            assertThat(last.tradeSamples()).isEqualTo(50);
            assertThat(last.bookSamples()).isEqualTo(50);
            assertThat(last.fundingRate()).isEqualTo(0.00012);
            assertThat(last.openInterest()).isEqualTo(127.5);
        }
        report("row", events);
        report("seal24", seals);
    }

    private void update(FlowWindow flow, String symbol, String channel, String payload, Instant receipt, boolean measure)
            throws Exception {
        long start = System.nanoTime();
        FlowFeed.push(flow, symbol, channel, JSON.readTree(payload), receipt);
        if (measure) events[index++] = System.nanoTime() - start;
    }

    private static void report(String name, long[] times) {
        Arrays.sort(times);
        long p95 = times[(times.length * 95 - 1) / 100];
        System.out.printf(Locale.ROOT,
                "BENCH shadow-flow %s n=%d total_ms=%.3f p50_ms=%.6f p90_ms=%.6f p95_ms=%.6f p99_ms=%.6f max_ms=%.6f mean_ms=%.6f%n",
                name, times.length, Arrays.stream(times).sum() / 1e6, times[(times.length - 1) / 2] / 1e6,
                times[(times.length * 90 - 1) / 100] / 1e6,p95 / 1e6, times[(times.length * 99 - 1) / 100] / 1e6,
                times[times.length-1] / 1e6,Arrays.stream(times).average().orElseThrow() / 1e6);
        assertThat(p95).isLessThanOrEqualTo(10_000_000L);
    }
}

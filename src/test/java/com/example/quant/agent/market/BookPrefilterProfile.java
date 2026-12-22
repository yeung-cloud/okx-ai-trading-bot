package com.example.quant.agent.market;

import com.example.quant.crypto.filter.OrderBookPrefilter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeMap;

/**
 * Standalone synthetic book prefilter profile. No live or replay feed.
 * Run the same class files on the frozen V1 and current program classpaths.
 * The input stage supplies pre-verified snapshots. Transport and final approval are out of scope.
 */
public final class BookPrefilterProfile {
    private BookPrefilterProfile() {}

    public static void main(String[] args) throws Exception {
        boolean baseline = args.length == 1 && "V1".equals(args[0]);
        if (!baseline && !(args.length == 1 && "V2".equals(args[0]))) throw new IllegalArgumentException("V1 or V2");
        for (int local : baseline ? new int[]{0} : new int[]{0,2,20,40}) profile(local);
    }

    static void profile(int local) throws Exception {
        int rounds = 10;
        var fixture = new BookPrefilterParityTest.Fixture("99.99","100.01","100");
        var books = fixture.service(local == 0 ? null : symbol -> {
            int id = symbol.startsWith("ETH") ? 0 : symbol.startsWith("BTC") ? 1 :
                    Integer.parseInt(symbol.substring(3,symbol.indexOf('-')));
            return id < local ? fixture.event(symbol) : null;
        });
        var gate = new OrderBookPrefilter(books);
        var digest = MessageDigest.getInstance("SHA-256");
        long[] nanos = new long[rounds];
        for (int i = -2; i < rounds; i++) {
            int start = fixture.requests.get();
            long began = System.nanoTime();
            var outcome = BookPrefilterParityTest.run(gate,40);
            long elapsed = System.nanoTime() - began;
            int used = fixture.requests.get() - start;
            if (used != 40-local || outcome.passed().size() != 40 || outcome.books().size() != 40
                    || !outcome.rejected().isEmpty()) throw new AssertionError("INCOMPLETE_PREFILTER");
            if (i >= 0) {
                nanos[i] = elapsed;
                digest.update(outcome.passed().toString().getBytes(StandardCharsets.UTF_8));
                digest.update(new TreeMap<>(outcome.books()).toString().getBytes(StandardCharsets.UTF_8));
                System.out.printf("PREFILTER_SAMPLE local=%d rest=%d elapsed_ns=%d%n",local,used,elapsed);
            }
        }
        Arrays.sort(nanos);
        System.out.printf(java.util.Locale.ROOT,
                "PREFILTER_SYNTHETIC n=%d local=%d rest=%d p50_ms=%.6f p95_ms=%.6f p99_ms=%.6f max_ms=%.6f input_output_sha=%s%n",
                rounds,local,40-local,nanos[4]/1e6,nanos[9]/1e6,nanos[9]/1e6,nanos[9]/1e6,
                HexFormat.of().formatHex(digest.digest()));
    }
}

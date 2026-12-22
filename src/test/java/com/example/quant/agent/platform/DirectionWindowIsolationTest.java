package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class DirectionWindowIsolationTest {
    private static final Instant TIME = Instant.parse("2026-12-22T12:00:02Z");

    private static List<ContractCandle> candle(int price) {
        var n = BigDecimal.valueOf(price);
        return List.of(new ContractCandle(TIME.minusSeconds(302), n,n,n,n,BigDecimal.ONE));
    }

    @Test void ownerAndBindingScopeArePartOfTheLookupIncludingCachedReads() {
        var calls = new AtomicInteger();
        var cache = new DirectionCandles(new OkxMarketService(null) {
            @Override public List<ContractCandle> candles(String symbol, String bar, int count, Duration timeout) {
                return candle(calls.incrementAndGet());
            }
        });
        var symbol = "BTC-USDT-SWAP";
        AuthUserContext.withBoundOkxAccount("a", () -> {
            assertThat(cache.get(symbol,"5m",TIME)).isEqualTo(candle(1));
            return null;
        });
        AuthUserContext.withBoundOkxAccount("b", () -> {
            assertThat(cache.cached(symbol,"5m",TIME)).isEmpty();
            assertThat(cache.get(symbol,"5m",TIME)).isEqualTo(candle(2));
            return null;
        });
        AuthUserContext.runAs("a", () -> {
            assertThat(cache.cached(symbol,"5m",TIME)).isEmpty();
            assertThat(cache.get(symbol,"5m",TIME)).isEqualTo(candle(3));
        });
        AuthUserContext.withBoundOkxAccount("a", () -> {
            assertThat(cache.get(symbol,"5m",TIME)).isEqualTo(candle(1));
            return null;
        });
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test void oneColdReadDoesNotHoldAHashBucketLockAcrossAnExternalCall() throws Exception {
        String slow = "Aa-USDT-SWAP", fast = "BB-USDT-SWAP";
        assertThat(slow.hashCode()).isEqualTo(fast.hashCode());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cache = new DirectionCandles(new OkxMarketService(null) {
            @Override public List<ContractCandle> candles(String symbol, String bar, int count, Duration timeout) {
                if (symbol.equals(slow)) {
                    entered.countDown();
                    try { assertThat(release.await(5,TimeUnit.SECONDS)).isTrue(); }
                    catch (InterruptedException ex) { throw new AssertionError(ex); }
                }
                return candle(1);
            }
        });
        var a = new FutureTask<>(() -> cache.get(slow,"5m",TIME));
        var b = new FutureTask<>(() -> cache.get(fast,"5m",TIME));
        new Thread(a).start();
        try {
            assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();
            new Thread(b).start();
            assertThat(b.get(1,TimeUnit.SECONDS)).isEqualTo(candle(1));
        } finally {
            release.countDown();
            assertThat(a.get(2,TimeUnit.SECONDS)).isEqualTo(candle(1));
        }
    }
}

package com.example.quant.crypto;

import com.example.quant.okxtrade.OkxApiRejectedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OkxRestResilienceTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"balance","positions","config","max-size","set-leverage"})
    void verifiedUserBudgetsStayIndependentAndUnknownWorkConsumesEveryMatchingWindow(String name) {
        String path = "/api/v5/account/" + name;
        String method = "set-leverage".equals(name) ? "POST":"GET";
        int limit = "config".equals(name) ? 4 : 9;
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        assertEquals("unknown",gate.execute(path,method,() -> "unknown"));
        for (String uid : java.util.List.of("wallet-a","wallet-b")) {
            for (int i=1;i<limit;i++)
                assertEquals("ok",gate.executeForAccount(path,method,uid,() -> "ok"));
            assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                    () -> gate.executeForAccount(path,method,uid,() -> "must not run"));
            assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                    () -> gate.execute(path,method,() -> "must not run"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"order-algo,GET","order-algo,POST","cancel-algos,POST",
            "amend-algos,POST","close-position,POST"})
    void lessFrequentTradeOperationsRespectBothTheirOwnAndTheGroupLimit(String path,String method) {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        String full = "/api/v5/trade/"+path;
        for (int i=0;i<20;i++) assertEquals("ok",gate.execute(full,method,() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute(full+"?algoId=1",method,() -> "must not run"));
        for (int i=0;i<30;i++) assertEquals("ok",gate.execute("/api/v5/trade/order","GET",() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute("/api/v5/trade/order","GET",() -> "must not run"));
    }

    @Test
    void directionPreparationIsOnlyForQuietHealthyPublicRoutesAndDoesNotTakePermits() {
        var limits = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        var candles = OkxRestResilience.EndpointGroup.MARKET_CANDLES;
        assertThat(limits.sparePublicReads(OkxRestResilience.EndpointGroup.ACCOUNT)).isFalse();
        assertThat(limits.sparePublicReads(OkxRestResilience.EndpointGroup.TRADE)).isFalse();
        for (int i=0;i<9;i++) {
            assertThat(limits.sparePublicReads(candles)).isTrue();
            assertThat(limits.execute("/api/v5/market/candles","GET",() -> 1)).isOne();
        }
        assertThat(limits.sparePublicReads(candles)).isFalse();
        for (int i=0;i<9;i++)
            assertThat(limits.execute("/api/v5/market/candles","GET",() -> 1)).isOne();
        var funding = OkxRestResilience.EndpointGroup.PUBLIC_DATA;
        limits.circuitBreaker(funding).transitionToOpenState();
        assertThat(limits.sparePublicReads(funding)).isFalse();
    }

    @Test void scopedPendingAlgoReadsDoNotExhaustOrdinaryTradingQuotaForUnrelatedWallets() {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        String path = "/api/v5/trade/orders-algo-pending";
        for (int i=0;i<5;i++) for (int j=0;j<9;j++)
            assertEquals("ok",gate.executeForAccount(path,"GET","owner-"+i,() -> "ok"));
        for (int i=0;i<5;i++) assertEquals("ok",gate.execute("/api/v5/trade/order","GET",() -> "ok"));
        assertEquals("ok",gate.execute("/api/v5/trade/close-position","POST",() -> "ok"));
        for (int i=0;i<44;i++) assertEquals("ok",gate.execute("/api/v5/trade/order","GET",() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute("/api/v5/trade/order","GET",() -> "must not run"));
    }

    @Test void aPermitReturningAfterTheLeaderFillsTheRollingQuotaStillWakesItsFollowers() throws Exception {
        // Two normal waiters both saw unused rolling quota at enqueue. The first will take
        // the last free slot. The second needs a timer even if it was not next at that instant.
        var cfg = io.github.resilience4j.ratelimiter.RateLimiterConfig.custom()
                .limitRefreshPeriod(Duration.ofMillis(400)).limitForPeriod(2)
                .timeoutDuration(Duration.ofMillis(3500)).build();
        var local = io.github.resilience4j.ratelimiter.RateLimiter.of("rolling-test",cfg);
        var queue = new OkxPermitQueue(local,1);
        assertEquals(true,local.acquirePermission());
        assertEquals(true,local.acquirePermission());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Long> acquire = () -> {
                queue.acquire(false,null,"owner");
                return System.nanoTime();
            };
            var first = pool.submit(acquire);
            var second = pool.submit(acquire);
            long gap = Math.abs(first.get(4,java.util.concurrent.TimeUnit.SECONDS)
                    - second.get(4,java.util.concurrent.TimeUnit.SECONDS));
            org.assertj.core.api.Assertions.assertThat(gap/1e6).isBetween(1990.0,3000.0);
        } finally { pool.shutdownNow(); }
    }

    @Test void aVerifiedOpenAndImmediateProtectionDoNotStarveEachOther() {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        for (String step : new String[]{"balance","config","balance","max-size","positions","set-leverage",
                "positions","balance","positions","positions"}) {
            String path = "/api/v5/account/" + step;
            assertEquals("ok",gate.execute(path,"set-leverage".equals(step)?"POST":"GET",() -> "ok"));
        }
    }

    @Test void configHasASmallerRollingLimitEvenWhenBindingsAreKnown() {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        String path = "/api/v5/account/config";
        for (int i=0; i<4; i++) assertEquals("ok",gate.executeForAccount(path,"GET","a",() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.executeForAccount(path,"GET","a",() -> "must not run"));
        assertEquals("ok",gate.execute("/api/v5/account/positions","GET",() -> "ok"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"balance","positions","max-size","set-leverage","other"})
    void eachAccountResourceRetainsTheNineRequestCeilingAcrossQueryStrings(String name) {
        String path = "/api/v5/account/" + name;
        String method = "set-leverage".equals(name) ? "POST":"GET";
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        for (int i=0; i<9; i++) assertEquals("ok",gate.execute(path,method,() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute(path + "?instId=ETH-USDT-SWAP",method,() -> "must not run"));
        assertEquals("ok",gate.execute("/api/v5/trade/close-position","POST",() -> "ok"));
    }

    @Test void keyAliasesShareOneAlgoBudgetAndUnknownReadsNeverCreateNewCapacity() throws Exception {
        var identities = new OkxQuotaIdentity();
        var demo = com.example.quant.config.TradingMode.DEMO;
        var live = com.example.quant.config.TradingMode.LIVE;
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var uid = json.readTree("{\"code\":\"0\",\"data\":[{\"uid\":\"101\"}]}");
        identities.observe(demo,"alias1",uid);
        identities.observe(demo,"alias2",uid);
        identities.observe(live,"alias1",uid);
        identities.observe(demo,"unrelated",json.readTree("{\"code\":\"0\",\"data\":[{\"uid\":\"102\"}]}"));
        String first = identities.quota(demo,"alias1");
        String second = identities.quota(demo,"alias2");
        var different = identities.quota(demo,"unrelated");
        org.assertj.core.api.Assertions.assertThat(first).isNotEmpty().isNotEqualTo("101").isNotEqualTo("alias1")
                .isEqualTo(second).isNotEqualTo(different).isNotEqualTo(identities.quota(live,"alias1"));
        assertEquals("",identities.quota(demo,"unknown"));
        String path = "/api/v5/trade/orders-algo-pending";
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        for (int i=0; i<19; i++) assertEquals(i,gate.executeForAccount(path,"GET",i%2==0?first:second,number(i)));
        assertEquals("shared",gate.execute(path,"GET",() -> "shared"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.executeForAccount(path,"GET",second,() -> "must not run"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute(path,"GET",() -> "must not run"));
        assertEquals("ok",gate.executeForAccount(path,"GET",different,() -> "ok"));
        assertEquals("ok",gate.execute("/api/v5/trade/orders-pending","GET",() -> "ok"));
        identities.observe(demo,"alias1",json.readTree("{\"code\":\"0\",\"data\":[{\"uid\":\"0\"}]}"));
        identities.observe(demo,"alias2",json.readTree("{\"code\":\"503\",\"data\":[{\"uid\":\"101\"}]}"));
        assertEquals("",identities.quota(demo,"alias1"));
        assertEquals("",identities.quota(demo,"alias2"));
    }

    private static java.util.function.Supplier<Integer> number(int i) { return () -> i; }

    @Test void protectionScopeIsNestedAndCannotLeakToTheNextAgent() {
        String path = "/api/v5/account/positions";
        assertEquals(false,OkxRequestPriority.urgent(path,false));
        try (var outer = OkxRequestPriority.protection(true)) {
            try (var inner = OkxRequestPriority.protection(true)) {
                assertEquals(true,OkxRequestPriority.urgent(path,false));
            }
            assertEquals(true,OkxRequestPriority.urgent(path,false));
        }
        assertEquals(false,OkxRequestPriority.urgent(path,false));
    }

    @Test void interruptionWithdrawsWaiterWithoutReservingALaterPermit() throws Exception {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ofSeconds(4));
        String path = "/api/v5/trade/orders-algo-pending";
        for (int i=0;i<20;i++) gate.executeForAccount(path,"GET","a",() -> "ok");
        var failures = new AtomicInteger();
        var waiting = new Thread(() -> {
            try {
                gate.executeForAccount(path,"GET","a",() -> { throw new AssertionError("late read"); });
            } catch (io.github.resilience4j.ratelimiter.RequestNotPermitted blocked) {
                if (Thread.currentThread().isInterrupted()) failures.incrementAndGet();
            }
        });
        waiting.start();
        long end = System.nanoTime()+1_000_000_000L;
        while (waiting.getState()!=Thread.State.TIMED_WAITING && System.nanoTime()<end) Thread.sleep(1);
        assertEquals("ok",gate.executeForAccount(path,"GET","b",() -> "ok"));
        waiting.interrupt();
        waiting.join(1_000);
        assertEquals(false,waiting.isAlive());
        assertEquals(1,failures.get());
        assertEquals("ok",gate.executeForAccount(path,"GET","b",() -> "ok"));
    }

    @Test void pendingAlgoReadsHaveAnIndependentCeilingAndCannotTakeEmergencyClosePermits() {
        var gate = new OkxRestResilience(null,Duration.ofMillis(10),1,Duration.ZERO);
        String path = "/api/v5/trade/orders-algo-pending";
        for (int i=0; i<20; i++) assertEquals("ok",gate.execute(path,"GET",() -> "ok"));
        assertThrows(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                () -> gate.execute(path + "?ordType=twap","GET",() -> "must not run"));
        assertEquals("ok",gate.execute("/api/v5/trade/close-position","POST",() -> "ok"));
    }

    @Test
    void closeUsesNextAllowedWindowEvenWhenOrdinaryReadsAlreadyFillIt() throws Exception {
        var result = OkxPermitProfile.run();
        assertEquals(OkxRestResilience.EndpointGroup.TRADE.limitForPeriod(), result.firstWindow());
        org.assertj.core.api.Assertions.assertThat(result.closeMs()).isLessThan(3_000);
        org.assertj.core.api.Assertions.assertThat(result.ordinaryBeforeClose()).isLessThan(50);
    }

    @Test
    void classifiesEndpointGroupsByOkxPath() {
        assertEquals(OkxRestResilience.EndpointGroup.MARKET_CANDLES,
                OkxRestResilience.classify("/api/v5/market/candles?instId=BTC-USDT-SWAP"));
        assertEquals(OkxRestResilience.EndpointGroup.MARKET_BOOKS,
                OkxRestResilience.classify("/api/v5/market/books?instId=BTC-USDT-SWAP&sz=50"));
        assertEquals(OkxRestResilience.EndpointGroup.RUBIK_STAT,
                OkxRestResilience.classify("/api/v5/rubik/stat/contracts/open-interest-history"));
        assertEquals(OkxRestResilience.EndpointGroup.ACCOUNT,
                OkxRestResilience.classify("/api/v5/account/balance"));
        assertEquals(OkxRestResilience.EndpointGroup.TRADE,
                OkxRestResilience.classify("/api/v5/trade/order"));
        assertEquals(OkxRestResilience.EndpointGroup.PUBLIC_DATA,
                OkxRestResilience.classify("/api/v5/public/funding-rate"));
    }

    @Test
    void retriesHttp429WithBackoffAndRecordsMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OkxRestResilience resilience = new OkxRestResilience(registry, Duration.ofMillis(10), 3, Duration.ofSeconds(2));
        AtomicInteger attempts = new AtomicInteger();

        String result = resilience.execute("/api/v5/market/candles", "GET", () -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("OKX HTTP 429: Too Many Requests");
            }
            return "OK";
        });

        assertEquals("OK", result);
        assertEquals(3, attempts.get());
        double hits = registry.get("okx.rest.rate_limit_hit")
                .tag("group", "okx-market-candles")
                .tag("code", "HTTP_429")
                .counter()
                .count();
        assertEquals(2.0, hits);
    }

    @Test
    void retriesOkx50011OnPostAndRecordsMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OkxRestResilience resilience = new OkxRestResilience(registry, Duration.ofMillis(10), 3, Duration.ofSeconds(2));
        AtomicInteger attempts = new AtomicInteger();

        String result = resilience.execute("/api/v5/trade/order", "POST", () -> {
            if (attempts.incrementAndGet() == 1) {
                throw OkxApiRejectedException.fromResponse("50011", "OKX code=50011, msg=Rate limit reached");
            }
            return "SUBMITTED";
        });

        assertEquals("SUBMITTED", result);
        assertEquals(2, attempts.get());
        double hits = registry.get("okx.rest.rate_limit_hit")
                .tag("group", "okx-trade")
                .tag("code", "OKX_50011")
                .counter()
                .count();
        assertEquals(1.0, hits);
    }

    @Test
    void doesNotBlindlyRetryPostOnIoException() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OkxRestResilience resilience = new OkxRestResilience(registry, Duration.ofMillis(10), 3, Duration.ofSeconds(2));
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(IllegalStateException.class, () ->
                resilience.execute("/api/v5/trade/order", "POST", () -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("OKX request failed", new IOException("connection reset"));
                }));

        assertEquals(1, attempts.get());
    }

    @Test
    void businessRejectionDoesNotOpenCircuitBreaker() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OkxRestResilience resilience = new OkxRestResilience(registry, Duration.ofMillis(5), 1, Duration.ofSeconds(2));

        for (int i = 0; i < 15; i++) {
            assertThrows(OkxApiRejectedException.class, () ->
                    resilience.execute("/api/v5/trade/order", "POST", () -> {
                        throw new OkxApiRejectedException("OKX code=51008, msg=Insufficient balance");
                    }));
        }

        assertEquals(CircuitBreaker.State.CLOSED,
                resilience.circuitBreaker(OkxRestResilience.EndpointGroup.TRADE).getState());
    }
}

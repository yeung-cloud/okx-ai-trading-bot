package com.example.quant.agent.platform;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.OkxRestResilience;
import com.example.quant.latency.ExecutionPulse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DirectionPreparationTest {
    static final String ETH = "ETH-USDT-SWAP";
    static final Instant START = Instant.parse("2026-12-22T09:01:06Z");
    final AtomicReference<Instant> now = new AtomicReference<>(START);
    final ExecutionPulse pulse = new ExecutionPulse();
    final OkxRestResilience resilience = mock(OkxRestResilience.class);
    final Source publicMarket = new Source();
    final DirectionCandles candles = new DirectionCandles(new OkxMarketService(publicMarket),
            new TradingProperties(TradingMode.DEMO,true,60,false),pulse);
    final DirectionalFlowAndAnchorAnalyzer flows = new DirectionalFlowAndAnchorAnalyzer(candles,null);
    final SingleSymbolEventDispatch.Route route = new SingleSymbolEventDispatch.Route(1L,"alpha",ETH,
            TradingAgentRunMode.AUTO,20,4,5,false,77L);

    final class Source extends OkxRestClient {
        final AtomicInteger reads = new AtomicInteger();
        final ObjectMapper json = new ObjectMapper();
        long millis;
        boolean gap;
        Runnable onFetch;
        @Override public JsonNode publicGet(String path, Duration timeout) {
            reads.incrementAndGet();
            if (onFetch != null) onFetch.run();
            String bar = path.split("&bar=")[1].split("&")[0];
            int period = switch (bar) {
                case "1m" -> 60;
                case "5m" -> 300;
                case "15m" -> 900;
                case "1H" -> 3600;
                case "4H" -> 14400;
                default -> throw new AssertionError(bar);
            };
            try { if (millis > 0) Thread.sleep(millis); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            long end = Math.floorDiv(now.get().getEpochSecond(),period)*period;
            var root = json.createObjectNode().put("code","0");
            var data = root.putArray("data");
            for (int i=0;i<120;i++) {
                if (gap && i == 15) continue;
                int close = 6000-i;
                data.addArray().add((end-i*period)*1000L).add(close-1).add(close+2)
                        .add(close-3).add(close).add(720).add(720).add(720).add(i==0?"0":"1");
            }
            return root;
        }
    }

    private List<?> evaluate() { return evaluate(candles,flows); }

    private List<?> evaluate(DirectionCandles candles, DirectionalFlowAndAnchorAnalyzer flows) {
        return AuthUserContext.withBoundOkxAccount("alpha", () -> {
            var bars = new DirectionalStructureAnalyzer(candles).analyze(ETH,6000.0,now.get());
            var pressure = flows.analyzeBoth(ETH,null,now.get());
            return List.of(bars,pressure,candles.get(ETH,"15m",now.get()));
        });
    }

    private DirectionPreparation setup() {
        candles.binding("alpha",77L);
        when(resilience.sparePublicReads(any())).thenReturn(true);
        return new DirectionPreparation(candles,flows,resilience,pulse,now::get,true);
    }

    /** Repeated, strictly paired profile run separately from the fast suite. */
    public static void main(String[] args) {
        var harness = new DirectionPreparationTest();
        harness.sameInputs(40,25);
    }

    @Test void identicalConfirmedInputsGiveIdenticalIndicatorsAndBars() {
        sameInputs(3,0);
    }

    private void sameInputs(int trials,int delay) {
        var baseline = new DirectionCandles(new OkxMarketService(publicMarket),
                new TradingProperties(TradingMode.DEMO,true,60,false),new ExecutionPulse());
        var beforeFlows = new DirectionalFlowAndAnchorAnalyzer(baseline,null);
        baseline.binding("alpha",77L);
        try (var warm=setup()) {
            evaluate(baseline,beforeFlows);
            evaluate();
            publicMarket.millis = delay;
            for (int i=1;i<=trials;i++) {
                now.set(START.plusSeconds(14_400L*i));
                int start = publicMarket.reads.get();
                long t = System.nanoTime();
                var first = evaluate(baseline,beforeFlows);
                long coldNs = System.nanoTime()-t;
                int cold = publicMarket.reads.get()-start;
                start = publicMarket.reads.get();
                t = System.nanoTime();
                for (int turn=0;turn<4;turn++) warm.fill(List.of(route));
                long backgroundNs=System.nanoTime()-t;
                int fetched=publicMarket.reads.get()-start;
                start=publicMarket.reads.get();
                t=System.nanoTime();
                var second = evaluate();
                long readyNs=System.nanoTime()-t;
                int misses=publicMarket.reads.get()-start;
                assertThat(second).isEqualTo(first);
                assertThat(cold).isGreaterThanOrEqualTo(8);
                assertThat(fetched).isBetween(cold,9);
                assertThat(misses).isZero();
                System.out.printf("PAIRED_DIRECTION trial=%d injected_ms=%d cold_ns=%d early_ns=%d ready_ns=%d cold_reads=%d early_reads=%d ready_reads=%d%n",
                        i,delay,coldNs,backgroundNs,readyNs,cold,fetched,misses);
            }
        }
    }

    @Test void earlyReadsEliminateSynchronousWaitWithoutChangingBarsOrMarketState() {
        try (var warm = setup()) {
            // Warm the JVM and compare with an independently loaded next bucket.
            var original = evaluate();
            now.set(START.plusSeconds(14400));
            publicMarket.millis=25;
            int before = publicMarket.reads.get();
            long start=System.nanoTime();
            var cold = evaluate();
            long coldNs=System.nanoTime()-start;
            int direct = publicMarket.reads.get()-before;
            assertThat(direct).isGreaterThanOrEqualTo(8);
            assertThat(cold.subList(0,2)).isEqualTo(original.subList(0,2));
            now.set(START.plusSeconds(28800));
            for (int i=0; i<4; i++) warm.fill(List.of(route));
            before=publicMarket.reads.get();
            start=System.nanoTime();
            var hot = evaluate();
            long hotNs=System.nanoTime()-start;
            int misses = publicMarket.reads.get()-before;
            System.out.printf("SIMULATED_DIRECTION public_ms=25 cold_reads=%d hot_reads=%d cold_ns=%d hot_ns=%d%n",
                    direct,misses,coldNs,hotNs);
            assertThat(misses).isZero();
            assertThat(hot.subList(0,2)).isEqualTo(cold.subList(0,2));
            assertThat(((List<?>) hot.get(2))).hasSize(119);
            assertThat(hotNs).isLessThan(coldNs);
        }
    }

    @Test void prepareIsInvisibleToProtectionUntilRequestedByTheTradingRules() {
        try (var warm=setup()) {
            for(int i=0;i<4;i++) warm.fill(List.of(route));
            int prepared=publicMarket.reads.get();
            AuthUserContext.withBoundOkxAccount("alpha", () -> {
                assertThat(candles.cached(ETH,"5m",START)).isEmpty();
                var list=candles.get(ETH,"5m",START);
                assertThat(list).hasSize(119);
                assertThat(publicMarket.reads.get()).isEqualTo(prepared);
                assertThat(candles.cached(ETH,"5m",START)).isEqualTo(list);
                assertThat(candles.cached(ETH,"5m",START.minusMillis(1))).isEmpty();
                assertThat(candles.get(ETH,"5m",START.plusSeconds(44))).isEqualTo(list);
                assertThat(publicMarket.reads.get()).isEqualTo(prepared);
                candles.get(ETH,"5m",START.plusSeconds(45));
                assertThat(publicMarket.reads.get()).isEqualTo(prepared+1);
                return null;
            });
        }
    }

    @Test void aGapLateResponseFeedResetOrBindingChangeNeverGrantsAWarmHit() {
        for (String failure : List.of("gap","late","feed","binding","owner","clock","closed")) {
            try (var warm=setup()) {
                publicMarket.gap = failure.equals("gap");
                for(int i=0;i<4;i++) warm.fill(List.of(route));
                int prepared=publicMarket.reads.get();
                switch (failure) {
                    case "late" -> now.set(now.get().minusMillis(1));
                    case "feed" -> { pulse.marketTrust(ETH,false,"GAP"); pulse.marketTrust(ETH,true,null); }
                    case "binding" -> candles.binding("alpha",78L);
                    case "clock" -> now.set(now.get().plusSeconds(47));
                    case "closed" -> now.set(now.get().plusSeconds(300));
                }
                AuthUserContext.withBoundOkxAccount(failure.equals("owner")?"beta":"alpha",() -> {
                    candles.get(ETH,"5m",now.get());
                    return null;
                });
                assertThat(publicMarket.reads.get()).as(failure).isEqualTo(prepared+1);
                candles.rebound(new OkxAccountBoundEvent("alpha"));
                now.set(START);
            }
        }
    }

    @Test void unavailableQuotaSkipsOnlyEarlyReadsAndAStalledProviderCannotHoldTheDecisionKey() throws Exception {
        try (var warm=setup()) {
            when(resilience.sparePublicReads(any())).thenReturn(false);
            warm.fill(List.of(route));
            assertThat(publicMarket.reads.get()).isZero();
            when(resilience.sparePublicReads(any())).thenReturn(true);
            var arrived=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var finished=new CountDownLatch(1);
            var failure=new AtomicReference<Throwable>();
            pulse.observe(new ExecutionPulse.Observer() {
                @Override public void measure(String phase,long nanos) {
                    if ("direction_warm".equals(phase)) finished.countDown();
                }
            });
            publicMarket.onFetch=() -> {
                if (!Thread.currentThread().getName().startsWith("quant-direction")) return;
                arrived.countDown();
                try {
                    assertThat(AuthUserContext.currentUsername()).isEmpty();
                    assertThat(release.await(5,TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException | RuntimeException | AssertionError ex) {
                    failure.compareAndSet(null,ex);
                }
            };
            warm.schedule(List.of(route));
            try {
                assertThat(arrived.await(2,TimeUnit.SECONDS)).isTrue();
                for(int i=0;i<1_000;i++) warm.schedule(List.of(route));
                evaluate();
                assertThat(publicMarket.reads.get()).isBetween(9,10);
            } finally {
                release.countDown();
                // The lane closes with shutdownNow. Finish the provider assertions before closing it.
                assertThat(finished.await(2,TimeUnit.SECONDS)).isTrue();
                assertThat(failure.get()).isNull();
            }
        }
    }
}

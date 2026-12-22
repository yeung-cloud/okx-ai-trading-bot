package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Scenario;
import com.example.quant.crypto.OkxRestResilience;
import com.example.quant.okxtrade.OkxPositionMode;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real local group limiters in front of in-process responses, no actual exchange. A full simulated
 * position snapshot and a verified position-mode read each consume one ACCOUNT permission. This
 * intentionally excludes background portfolio refresh, bill synchronization and real transport.
 * By default every owner has unknown UID. The optional VERIFIED scenario passes distinct test
 * UID mappings through the production limiter. API key aliasing is exercised by OkxRestClientTest.
 */
public final class ExecutionQuotaProfile {
    private ExecutionQuotaProfile() {}
    private static boolean verified;

    static final class Limited extends Scenario {
        final OkxRestResilience limiter;
        final LongAdder denied = new LongAdder();
        final Map<Long, Map<String, LongAdder>> counts = new ConcurrentHashMap<>();
        final Map<Long, Map<String, LongAdder>> nanos = new ConcurrentHashMap<>();

        Limited(int count, boolean events, OkxRestResilience limiter) throws Exception {
            super(count,"DISTINCT",0,0,events);
            this.limiter = limiter;
        }

        private <T> T perform(String path,String verb,Supplier<T> request) {
            if (registration) return request.get();
            var account = current();
            long id = account.a.getId();
            String phase = account.posts == 0 ? "open" : "protect";
            String key = phase + "_" + OkxRestResilience.classify(path).name();
            var counter = counts.computeIfAbsent(id,i -> new ConcurrentHashMap<>()).computeIfAbsent(key,i -> new LongAdder());
            var wait = nanos.computeIfAbsent(id,i -> new ConcurrentHashMap<>()).computeIfAbsent(key,i -> new LongAdder());
            counter.increment();
            long start = System.nanoTime();
            boolean[] admitted = {false};
            try {
                Supplier<T> attempted = () -> {
                    wait.add(System.nanoTime() - start);
                    admitted[0] = true;
                    return request.get();
                };
                if (verified && events != null)
                    return org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                            limiter,"executeForAccount",path,verb,"testOwner"+id,attempted);
                return limiter.execute(path,verb,attempted);
            } catch (io.github.resilience4j.ratelimiter.RequestNotPermitted denied) {
                this.denied.increment();
                System.err.printf(Locale.ROOT,"PERMIT_DENIED id=%d phase=%s route=%s elapsedMs=%.4f counts=%s%n",
                        id,phase,path.split("[?]")[0],(System.nanoTime()-start)/1e6,counts);
                throw denied;
            } finally {
                if (!admitted[0]) wait.add(System.nanoTime() - start);
            }
        }

        @Override OkxPositionMode positionMode() {
            return perform("/api/v5/account/config","GET",super::positionMode);
        }

        @Override JsonNode get(String path) {
            return perform(path,"GET",() -> super.get(path));
        }

        @Override List<PositionSummary> open() {
            return perform("/api/v5/account/positions","GET",super::open);
        }

        @Override JsonNode checkedPost(String path, Map<String,Object> payload, Runnable check) {
            return perform(path,"POST",() -> {
                check.run();
                return super.post(path,payload);
            });
        }

        @Override JsonNode post(String path, Map<String,Object> payload) {
            return perform(path,"POST",() -> super.post(path,payload));
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "VERIFIED".equals(args[1])) verified = true;
        if (args.length != (verified ? 2 : 1) || !List.of("V1","V2").contains(args[0]))
            throw new IllegalArgumentException("V1 or V2 [VERIFIED]");
        boolean event = "V2".equals(args[0]);
        assertThat(Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"))).isEqualTo(event);
        try {
            for (int i=0;i<4;i++) sample(event,1,-1,OkxRestResilience.defaultInstance());
            for (int count : new int[]{1,5}) {
                for (int i=0;i<(count==1?10:3);i++) sample(event,count,i,OkxRestResilience.defaultInstance());
            }
            // Burst at the same group limiter across repeated opportunities, without resetting quota.
            var shared = OkxRestResilience.defaultInstance();
            for (int i=0;i<5;i++) sample(event,1,i+10,shared);
        } finally {
            SingleSymbolBenchmarkFixture.shutdown();
        }
    }

    static void sample(boolean event,int count,int trial, OkxRestResilience limiter) throws Exception {
        try (var fixture = new Limited(count,event,limiter)) {
            fixture.prepare();
            long start = fixture.execute(0);
            for (var c : fixture.all.values()) {
                String tag = c.posts==1 ? "SENT" : String.valueOf(c.a.getLastSummary()).split("[: ：]")[0];
                if (trial >= 0) {
                    var byGroup = new java.util.TreeMap<>(fixture.counts.getOrDefault(c.a.getId(),Map.of()));
                    var elapsed = fixture.nanos.getOrDefault(c.a.getId(), Map.of());
                    StringBuilder detail = new StringBuilder();
                    for (var entry : byGroup.entrySet()) {
                        String k = entry.getKey();
                        detail.append(String.format(Locale.ROOT," %s=%d/%.4f",k,entry.getValue().sum(),elapsed.get(k).sum()/1e6));
                    }
                    System.out.printf(Locale.ROOT,"QUOTA agents=%d trial=%d id=%d uid=%s evaluation=%s decision=%.4f post=%s protection=%s status=%s%s%n",
                            count,trial,c.a.getId(),verified?"VERIFIED":"UNKNOWN",c.eval==0?"NA":String.format(Locale.ROOT,"%.4f",(c.eval-start)/1e6),
                            (c.done-start)/1e6,c.posts==0?"NA":String.format(Locale.ROOT,"%.4f",(c.allowed-start)/1e6),
                            c.protectedDone==0?"NA":String.format(Locale.ROOT,"%.4f",(c.protectedDone-c.allowed)/1e6),tag,detail);
                }
                assertThat(c.posts).isBetween(0,1);
                if (c.posts == 1) {
                    assertThat(c.checked).isOne();
                    assertThat(c.protectedCount).isPositive();
                    assertThat(c.protectedDone).isGreaterThan(c.allowed);
                    assertThat(c.approved).isPositive();
                    assertThat(c.postMs-c.evalMs).isLessThanOrEqualTo(5000);
                }
            }
            assertThat(fixture.denied.sum()).isZero();
        }
    }
}

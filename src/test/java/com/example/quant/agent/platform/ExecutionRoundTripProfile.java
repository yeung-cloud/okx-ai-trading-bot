package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Scenario;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline test with real elapsed delays on EVERY mocked pre-submit REST read,
 * position snapshot and leverage acknowledgement, plus one separate order response.
 * Does not emulate a production network, real fills, retry jitter or exchange processing.
 */
public final class ExecutionRoundTripProfile {
    private ExecutionRoundTripProfile() {}

    private static final class Delayed extends Scenario {
        private final AtomicInteger calls = new AtomicInteger();
        private final LongAdder aggregate = new LongAdder();
        private final int millis;

        Delayed(boolean events, int millis) throws Exception {
            super(1,"SINGLE",0,0,events);
            this.millis = millis;
        }

        private boolean measuring() { return !protectionRound && !registration && current().posts == 0; }

        private void delay(boolean beforeSend) {
            if (beforeSend) calls.incrementAndGet();
            long start = System.nanoTime();
            try { Thread.sleep(millis); }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("probe interrupted",ex);
            }
            if (beforeSend) aggregate.add(System.nanoTime() - start);
        }
        @Override JsonNode get(String path) {
            if (measuring()) delay(true);
            return super.get(path);
        }
        @Override List<PositionSummary> open() {
            if (measuring()) delay(true);
            return super.open();
        }
        @Override JsonNode post(String path,Map<String,Object> payload) {
            boolean leverage = path.endsWith("account/set-leverage");
            boolean entry = measuring() && path.endsWith("trade/order");
            if (leverage && measuring()) delay(true);
            var result = super.post(path,payload);
            if (entry) {
                delay(false);
                current().ack = System.nanoTime();
            }
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !List.of("V1","V2").contains(args[0])) throw new IllegalArgumentException("V1 or V2");
        boolean event = "V2".equals(args[0]);
        assertThat(Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"))).isEqualTo(event);
        try {
            for (int i=0; i<5; i++) sample(event,0,-1);
            for (int delay : new int[]{10,25,50,100,500,1000,3000}) {
                int repeats = delay<=25 ? 20 : delay<=100 ? 5 : 1;
                for (int i = 0; i < repeats; i++) sample(event,delay,i);
            }
        } finally { SingleSymbolBenchmarkFixture.shutdown(); }
    }

    private static void sample(boolean events,int delay,int trial) throws Exception {
        try (var fixture = new Delayed(events, delay)) {
            fixture.prepare();
            long start = fixture.execute(0);
            var agent = fixture.all.get(1L);
            String tag = agent.posts==1 ? "SENT" : String.valueOf(agent.a.getLastSummary()).split("[: ：]")[0];
            if (trial >= 0) System.out.printf(Locale.ROOT,
                    "TRANSPORT ms=%d trial=%d calls=%d cumulativeWait=%.4f decision=%.4f post=%s ack=%s status=%s%n",
                    delay,trial,fixture.calls.get(),fixture.aggregate.sum()/1e6,(agent.done-start)/1e6,
                    agent.posts==1 ? String.format(Locale.ROOT,"%.4f",(agent.allowed-start)/1e6) : "NA",
                    agent.posts==1 ? String.format(Locale.ROOT,"%.4f",(agent.ack-agent.allowed)/1e6) : "NA",tag);
            assertThat(agent.posts).isBetween(0,1);
            if (agent.posts == 1) {
                assertThat(agent.checked).isOne();
                assertThat(agent.approved).isPositive();
                assertThat(agent.postMs-agent.evalMs).isLessThanOrEqualTo(5000);
                fixture.reconcile();
            } else {
                assertThat(tag).contains("STALE");
            }
        }
    }
}

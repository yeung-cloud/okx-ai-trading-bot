package com.example.quant.agent.platform;

import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Scenario;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Elapsed time counterpart to the deterministic phase sweep. Runs the original strategy, journal,
 * risk and gateway against scripted REST in DEMO. There is no exchange or real account.
 * The legacy tick's phase is prescribed, its wait and the quote lifetime elapse in real time.
 * Compare the first timer opportunity with the first WS wakeup. Other ticks are outside this trial.
 */
public final class ExecutionWindowProfile {
    private ExecutionWindowProfile() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !List.of("V1","V2").contains(args[0])) throw new IllegalArgumentException("V1 or V2");
        boolean events = args[0].equals("V2");
        assertThat(Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"))).isEqualTo(events);
        var timer = Executors.newSingleThreadScheduledExecutor();
        try {
            String signal = reference();
            for (int i=0; i<8; i++) {
                try (var warm = new Scenario(1,"SINGLE",0,0,events)) {
                    warm.prepare();
                    warm.execute(0);
                    assertThat(warm.all.get(1L).signal).isEqualTo(signal);
                    warm.reconcile();
                }
            }
            for (int width : new int[]{100,250,500,1000,2000,5000}) {
                for (int phase=35; phase<2000; phase+=100) {
                    run(timer, events, width, phase, signal);
                }
            }
        } finally {
            timer.shutdownNow();
            assertThat(timer.awaitTermination(5,TimeUnit.SECONDS)).isTrue();
            SingleSymbolBenchmarkFixture.shutdown();
        }
    }

    private static String reference() throws Exception {
        // Eligibility is established on identical initial input at t=0, never from a price move alone.
        try (var control = new Scenario(1,"SINGLE",0,0,false)) {
            control.prepare();
            control.referenceOnly = true;
            control.execute(0);
            var c = control.all.get(1L);
            assertThat(c.validDecision).isTrue();
            assertThat(c.checked).isOne();
            assertThat(c.posts).isOne();
            return c.signal;
        }
    }

    private static void run(ScheduledExecutorService timer, boolean events, int width, int phase,
                            String reference) throws Exception {
        try (var s = new Scenario(1,"SINGLE",0,width,events)) {
            s.prepare();
            s.completions = new CountDownLatch(events ? 2 : 1);
            var c = s.all.get(1L);
            var open = Scenario.book(c.symbol,T,true);
            var closed = Scenario.book(c.symbol,T.plusMillis(width),false);
            s.baseMillis = 0;
            long start = s.started = System.nanoTime();
            assertThat(s.store.accept(open)).isTrue();
            var closing = timer.schedule(() -> {
                long actual = System.nanoTime();
                assertThat(s.store.accept(closed)).isTrue();
                if (events) s.events.publish(closed,actual);
                return actual;
            }, width*1_000_000L - (System.nanoTime()-start), TimeUnit.NANOSECONDS);
            if (events) {
                s.events.publish(open,start);
            } else {
                long remaining = phase*1_000_000L - (System.nanoTime()-start);
                if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
                s.engine.tick();
            }
            long closedAt = closing.get(10,TimeUnit.SECONDS);
            assertThat(s.completions.await(10,TimeUnit.SECONDS)).as("worker drain %d/%d",width,phase).isTrue();
            assertThat(s.failure.get()).isNull();
            assertThat(c.error).isEmpty();
            assertThat(c.posts).isBetween(0,1);
            boolean detected = c.detectedAt > 0 && c.detectedMs < width;
            boolean evaluated = detected && c.eval > 0 && c.evalMs < width;
            String outcome;
            if (c.posts == 1) {
                assertThat(c.signal).isEqualTo(reference);
                assertThat(c.checked).isOne();
                assertThat(c.approved).isPositive();
                assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                assertThat(c.protectedCount).isGreaterThanOrEqualTo(1);
                outcome = c.postMs >= width ? "POSTED_LATE" : "ALLOWED";
            } else if (!evaluated) outcome = "MISSED";
            else if (!c.risk.isEmpty()) outcome = "RISK_REJECTED";
            else if (String.valueOf(c.a.getLastSummary()).startsWith("ENTRY_SIGNAL_STALE")) outcome = "EXPIRED_REJECTED";
            else if (String.valueOf(c.a.getLastSummary()).startsWith("ENTRY_SIGNAL_DRIFT")) outcome = "MARKET_REJECTED";
            else throw new AssertionError("Unclassified outcome: "+c.a.getLastDecision());
            System.out.printf(Locale.ROOT,
                    "WALL width=%d phase=%d actualClose=%.4f raw=2 legal=1 detected=%d evaluated=%d posts=%d postMs=%s outcome=%s%n",
                    width, phase, (closedAt-start)/1e6, detected?1:0, evaluated?1:0, c.posts,
                    c.posts == 1 ? String.format(Locale.ROOT,"%.4f",(c.allowed-start)/1e6) : "NA", outcome);
            assertThat(outcome).isNotEqualTo("POSTED_LATE");
        }
    }
}

package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.realtime.event.MarketEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * One attempt per trial, real elapsed time, simulated DEMO transport. The second book is
 * applied to the market store without requesting a second attempt. An in-flight REST read
 * returns the book visible when the request began. This deliberately exercises the gap
 * between the last price read and the send callback, independent of the next scheduler wake.
 */
public final class TimedEntryWindow {
    private TimedEntryWindow() {}

    private static final class Trial extends Scenario {
        final Account account = new Account(1,owner(1),ETH);
        final AtomicInteger calls = new AtomicInteger();
        final LongAdder waitNanos = new LongAdder();
        final int waitMs;
        volatile Instant epoch = Instant.now();
        volatile MarketEvent.BookEvent depth;
        volatile long firstBook;
        volatile long withdrawn;
        volatile boolean withdrawnAtSend;

        Trial(boolean events, int waitMs) throws Exception {
            super(0,"SINGLE",0,0,events);
            this.waitMs = waitMs;
            all.put(1L,account);
            owners.put(account.a.getUserName(),List.of(account));
            symbols.add(ETH);
            account.a.setNextTradeAt(epoch.minusSeconds(1));
            prepare();
        }

        @Override Instant now() {
            return epoch == null ? Instant.now() : epoch.plusMillis(offset());
        }

        void start() throws InterruptedException {
            // A bar boundary is a different market event. Avoid it in this controlled experiment.
            long toMinute = 60_000 - System.currentTimeMillis() % 60_000;
            if (toMinute < 7_000) Thread.sleep(toMinute+5);
            epoch = Instant.ofEpochMilli(System.currentTimeMillis());
            var end = epoch.truncatedTo(ChronoUnit.MINUTES);
            for (int i=60; i>0; i--) {
                var open = end.minusSeconds(60L*i);
                var close = open.plusSeconds(60);
                assertThat(store.accept(new MarketEvent.CandleEvent(ETH,"1m",open,P,n("100.1"),n("99.9"),
                        P,BigDecimal.TEN,true,close,close))).isTrue();
            }
            var prior = epoch.minusMillis(1);
            assertThat(store.accept(new MarketEvent.TickEvent(ETH,P,P,P,BigDecimal.ONE,prior,prior))).isTrue();
            completions = new CountDownLatch(1);
            baseMillis = 0;
            depth = book(ETH,epoch,true);
            started = System.nanoTime();
            assertThat(store.accept(depth)).isTrue();
        }

        long withdraw() {
            var next = book(ETH,now(),false);
            assertThat(store.accept(next)).isTrue();
            depth = next;
            withdrawn = System.nanoTime();
            return withdrawn;
        }

        private void delay() {
            if (registration || started==0 || account.posts!=0) return;
            calls.incrementAndGet();
            long begin=System.nanoTime();
            try {
                long deadline=begin + TimeUnit.MILLISECONDS.toNanos(waitMs);
                for (long left; (left=deadline-System.nanoTime())>0; ) TimeUnit.NANOSECONDS.sleep(left);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("simulation interrupted",ex);
            }
            waitNanos.add(System.nanoTime()-begin);
        }

        @Override JsonNode get(String path) {
            if (path.contains("market/books")) {
                var q=depth;
                if (firstBook==0) firstBook=System.nanoTime();
                delay();
                return row(Map.of("instId",ETH, "ts",q.eventTime().toEpochMilli(),
                        "bids",List.of(List.of(q.bids().get(0).price(),"100")),
                        "asks",List.of(List.of(q.asks().get(0).price(),"100"))));
            }
            delay();
            return super.get(path);
        }

        @Override List<PositionSummary> open() {
            delay();
            return super.open();
        }

        @Override JsonNode post(String path,Map<String,Object> payload) {
            if (path.endsWith("account/set-leverage")) delay();
            if (path.endsWith("trade/order") && account.posts==0) withdrawnAtSend = withdrawn!=0;
            return super.post(path,payload);
        }

        String order() {
            var item=account.entry;
            var trade=account.trade;
            return String.join("|",item.path("ordType").asText(),item.path("side").asText(),
                    item.path("px").asText(),item.path("sz").asText(),String.valueOf(trade.getLeverage()),
                    String.valueOf(trade.getSlPrice()), String.valueOf(trade.getTpPrice()),
                    String.valueOf(trade.getTp2Price()), String.valueOf(trade.getTp3Price()));
        }

        String check(String reference) throws InterruptedException {
            assertThat(completions.await(10,TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
            var a=account;
            assertThat(a.error).isEmpty();
            assertThat(a.plans).isOne();
            assertThat(a.validDecision).isTrue();
            if (reference!=null) assertThat(a.signal).isEqualTo(reference);
            assertThat(a.posts).isBetween(0,1);
            assertThat(a.done).isGreaterThan(started);
            if (a.posts==0) {
                assertThat(a.protectedCount).isZero();
                assertThat(a.trade).isNull();
                assertThat(a.a.getPendingEntryJson()).isNull();
                return String.valueOf(a.a.getLastSummary()).split(":",2)[0];
            }
            assertThat(a.checked).isOne();
            assertThat(a.approved).isBetween(started,a.allowed);
            assertThat(a.protectedCount).isPositive();
            assertThat(a.trade.getConfirmedStopSize()).isEqualByComparingTo(a.a.getActiveContractSize());
            assertThat(a.trade.getConfirmedStopPrice()).isEqualByComparingTo(a.trade.getSlPrice());
            return "SENT";
        }

        Long duration(long stop) { return stop==0 ? null : stop-started; }
    }

    private static String warm(boolean events) throws Exception {
        String signal=null;
        for (int i=0; i<6; i++) {
            try (var t=new Trial(events,0)) {
                t.start();
                if (events) t.events.publish(t.depth,t.started);
                else t.engine.tick();
                assertThat(t.check(signal)).isEqualTo("SENT");
                signal=t.account.signal;
            }
        }
        return signal;
    }

    private static void run(ScheduledExecutorService clock,boolean events,String signal,
                            int width,int phase,int delay) throws Exception {
        try (var trial=new Trial(events,delay)) {
            trial.start();
            long start=trial.started;
            var closing=clock.schedule(trial::withdraw,start+width*1_000_000L-System.nanoTime(),TimeUnit.NANOSECONDS);
            if (events) trial.events.publish(trial.depth,start);
            else {
                long wait=start+phase*1_000_000L-System.nanoTime();
                if (wait>0) TimeUnit.NANOSECONDS.sleep(wait);
                trial.engine.tick();
            }
            long end=closing.get(10,TimeUnit.SECONDS);
            var reason=trial.check(signal);
            var c=trial.account;
            var out=json.createObjectNode().put("simulation",true).put("version",events?"V2":"V1")
                    .put("width",width).put("phase",phase).put("delay",delay)
                    .put("closedNs",end-start).put("evalNs",trial.duration(c.eval))
                    .put("bookNs",trial.duration(trial.firstBook)).put("postNs",trial.duration(c.allowed))
                    .put("finishNs",trial.duration(c.done)).put("protectedNs",trial.duration(c.protectedDone))
                    .put("checks",c.checked).put("approved",c.approved>0).put("posts",c.posts)
                    .put("calls",trial.calls.get()).put("delayNs",trial.waitNanos.sum())
                    .put("signal",c.signal).put("order",c.posts==1?trial.order():null)
                    .put("protected",c.protectedCount>0).put("withdrawnAtSend",trial.withdrawnAtSend)
                    .put("reason",reason);
            System.out.println("CROSS_WINDOW "+out);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2 || !List.of("V1","V2").contains(args[0])
                || !List.of("smoke","full").contains(args[1])) throw new IllegalArgumentException("V1|V2 smoke|full");
        boolean events="V2".equals(args[0]);
        assertThat(Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> "configureDispatch".equals(m.getName()))).isEqualTo(events);
        var timer=Executors.newSingleThreadScheduledExecutor();
        try {
            var reference=warm(events);
            if ("smoke".equals(args[1])) {
                run(timer,events,reference,100,35,25);
                run(timer,events,reference,250,35,10);
                run(timer,events,reference,500,35,25);
                run(timer,events,reference,500,935,10);
            } else {
                for (int phase : new int[]{35,435,935,1435,1935})
                    for (int cost : new int[]{10,25,50,100})
                        for (int ms : new int[]{100,250,500,1000,2000,5000})
                            run(timer,events,reference,ms,phase,cost);
            }
            System.out.println("CROSS_WINDOW_COMPLETE "+args[0]);
        } finally {
            timer.shutdownNow();
            assertThat(timer.awaitTermination(5,TimeUnit.SECONDS)).isTrue();
            SingleSymbolBenchmarkFixture.shutdown();
        }
    }
}

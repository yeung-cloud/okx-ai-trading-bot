package com.example.quant.agent.market;

import com.example.quant.agent.scan.ScanContext;
import com.example.quant.agent.scan.ScanRunStatus;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterFunnel;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.OrderBookPrefilter;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueuedBookPrefilterTest {
    private static FilterOutcome sample(int count) {
        return new FilterOutcome(IntStream.range(0,count).mapToObj(i -> new FilterContext("A"+i+"-USDT-SWAP",
                "A"+i,BigDecimal.TEN,BigDecimal.TEN,null,null,null,null,null)).toList(),List.of(),new FilterFunnel());
    }

    private static OrderBookLiquiditySnapshot result(String id,boolean pass) {
        return new OrderBookLiquiditySnapshot(id,BigDecimal.TEN,BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ONE,
                BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ZERO,pass,pass?null:"LOW_DEPTH",Instant.EPOCH);
    }

    private static class Quotes extends OrderBookLiquidityService {
        final CountDownLatch four = new CountDownLatch(4);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch inspected = new CountDownLatch(1);
        final AtomicInteger sent = new AtomicInteger();
        final AtomicInteger busy = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        volatile boolean warm;
        Quotes() { super(null,new AgentProperties(),null); }

        @Override public OrderBookLiquiditySnapshot prefilter(String id) {
            int number = Integer.parseInt(id.substring(1,id.indexOf('-')));
            if (number<4) return null;
            if (number==15 && warm) inspected.countDown();
            return warm ? result(id,number!=7) : null;
        }
        @Override public OrderBookLiquiditySnapshot snapshot(String id,Duration timeout) {
            sent.incrementAndGet();
            peak.accumulateAndGet(busy.incrementAndGet(),Math::max);
            four.countDown();
            try {
                if (!release.await(4,TimeUnit.SECONDS)) throw new AssertionError("REST call not released");
                return result(id,!id.equals("A7-USDT-SWAP"));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return null;
            } finally { busy.decrementAndGet(); }
        }
    }

    @Test void disabledWebsocketsDoNotPollTheSameMissesDuringRateOrNetworkWaits() {
        var attempts = new AtomicInteger();
        var quotes = new Quotes() {
            @Override public OrderBookLiquiditySnapshot prefilter(String id) {
                attempts.incrementAndGet();
                return null;
            }
        };
        var settings = new com.example.quant.config.RealtimeProperties();
        settings.ws().setEnabled(false);
        quotes.observeMarketUpdates(settings);
        quotes.release.countDown();
        var result = new OrderBookPrefilter(quotes).apply(sample(25),ScanContext.unbounded("disabled"));
        assertThat(result.books()).hasSize(25);
        assertThat(attempts.get()).isEqualTo(25);
        assertThat(quotes.sent.get()).isEqualTo(25);
    }

    @Test void freshDataDuringAFullRateWindowCompletesWithoutSpendingNewPermits() throws Exception {
        var early = new CountDownLatch(24);
        var waiters = new CountDownLatch(4);
        var quotes = new Quotes() {
            @Override public OrderBookLiquiditySnapshot prefilter(String id) {
                if (Integer.parseInt(id.substring(1,id.indexOf('-')))>=24) waiters.countDown();
                return warm ? result(id,!id.equals("A7-USDT-SWAP")) : null;
            }
            @Override public OrderBookLiquiditySnapshot snapshot(String id, Duration timeout) {
                early.countDown();
                return super.snapshot(id,timeout);
            }
        };
        quotes.release.countDown();
        var gate = new OrderBookPrefilter(quotes);
        var caller = Executors.newSingleThreadExecutor();
        var input=sample(28);
        try {
            long started=System.nanoTime();
            var run = caller.submit(() -> gate.apply(input,ScanContext.unbounded("limited")));
            assertThat(early.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(waiters.await(1,TimeUnit.SECONDS)).isTrue();
            Thread.sleep(100);
            assertThat(run).isNotDone();
            assertThat(quotes.sent.get()).isEqualTo(24);
            quotes.warm=true;
            var result=run.get(3,TimeUnit.SECONDS);
            long elapsed=System.nanoTime()-started;
            System.out.printf("SIMULATED_QUOTA n=28 reads=%d elapsedNs=%d%n",quotes.sent.get(),elapsed);
            assertThat(result.passed()).hasSize(27);
            assertThat(result.books()).hasSize(28);
            assertThat(result.rejected()).hasSize(1);
            assertThat(quotes.sent.get()).isEqualTo(24);
        } finally {
            caller.shutdownNow();
            assertThat(caller.awaitTermination(2,TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void coldRateWindowStillWaitsUntilTheOldestRequestExpires() {
        var quotes = new Quotes();
        quotes.release.countDown();
        var gate=new OrderBookPrefilter(quotes);
        long start=System.nanoTime();
        var result=gate.apply(sample(25),ScanContext.unbounded("limited"));
        assertThat(System.nanoTime()-start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(2));
        assertThat(result.books()).hasSize(25);
        assertThat(quotes.sent.get()).isEqualTo(25);
    }

    @Test void failedExchangeReadsRemainIsolatedAndCannotAuthorizeAnUnknownBook() {
        var quotes = new Quotes() {
            @Override public OrderBookLiquiditySnapshot snapshot(String id,Duration timeout) {
                if (id.startsWith("A3-")) throw new IllegalStateException("unavailable");
                return result(id,true);
            }
        };
        var scan=new OrderBookPrefilter(quotes).apply(sample(12),ScanContext.unbounded("failure"));
        assertThat(scan.books()).hasSize(11).doesNotContainKey("A3-USDT-SWAP");
        assertThat(scan.passed()).hasSize(11);
        assertThat(scan.rejected()).hasSize(1);
        assertThat(scan.rejected().get(0).context().instId()).isEqualTo("A3-USDT-SWAP");
    }

    @Test void oneLocalProviderFailureFallsBackWithoutHidingHealthyNeighbors() {
        var quotes = new Quotes() {
            @Override public OrderBookLiquiditySnapshot prefilter(String id) {
                if (id.startsWith("A2-")) throw new IllegalStateException("broken local data");
                return result(id,true);
            }
        };
        quotes.release.countDown();
        var before=sample(5);
        var scan=new OrderBookPrefilter(quotes).apply(before,ScanContext.unbounded("fault"));
        assertThat(scan.passed()).containsExactlyElementsOf(before.passed());
        assertThat(scan.books()).hasSize(5);
        assertThat(scan.rejected()).isEmpty();
        assertThat(quotes.sent.get()).isEqualTo(1);
    }

    @Test void newlyWarmQuotesCannotStrandTheRestOfTheListWhenNoRequestRemainsInFlight() {
        var quotes = new Quotes() {
            @Override public OrderBookLiquiditySnapshot prefilter(String id) {
                return warm ? result(id,true) : null;
            }
            @Override public OrderBookLiquiditySnapshot snapshot(String id,Duration unused) {
                warm=true;
                return result(id,true);
            }
        };
        var input=sample(40);
        var scan=new OrderBookPrefilter(quotes).apply(input,ScanContext.unbounded("fast"));
        assertThat(scan.passed()).containsExactlyElementsOf(input.passed());
        assertThat(scan.books()).hasSize(40);
    }

    @Test void waitingContractsCanUseNewDataWhileAllRestReadersAreBlocked() throws Exception {
        var quotes = new Quotes();
        var input = sample(16);
        var gate = new OrderBookPrefilter(quotes);
        var caller = Executors.newSingleThreadExecutor();
        try {
            var run = caller.submit(() -> gate.apply(input,ScanContext.unbounded("mixed")));
            assertThat(quotes.four.await(2,TimeUnit.SECONDS)).isTrue();
            quotes.warm = true;
            assertThat(quotes.inspected.await(1,TimeUnit.SECONDS)).as("fresh local quotes stuck behind REST").isTrue();
            assertThat(run).isNotDone();
            assertThat(quotes.busy.get()).isEqualTo(4);
            quotes.release.countDown();
            var result = run.get(2,TimeUnit.SECONDS);
            assertThat(result.passed()).containsExactlyElementsOf(input.passed().stream()
                    .filter(v -> !v.instId().startsWith("A7-")).toList());
            assertThat(result.rejected()).hasSize(1);
            assertThat(result.rejected().get(0).context()).isEqualTo(input.passed().get(7));
            assertThat(result.books()).hasSize(16);
            assertThat(quotes.sent.get()).isEqualTo(4);
            assertThat(quotes.peak.get()).isEqualTo(4);
        } finally {
            quotes.release.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(2,TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void timeoutCancelsOutstandingRequestsWithoutPublishingAnIncompleteScanAsComplete() {
        var quotes = new Quotes();
        quotes.warm=true;
        var now=Instant.now();
        var ctx = ScanContext.forTest("slow",now,now.plusMillis(400));
        try {
            var result = new OrderBookPrefilter(quotes).apply(sample(16),ctx);
            assertThat(ctx.status()).isEqualTo(ScanRunStatus.PARTIAL_TIMEOUT);
            assertThat(ctx.acceptingResults()).isFalse();
            assertThat(ctx.skippedByDeadline()).isEqualTo(4);
            assertThat(result.books()).hasSize(12);
            assertThat(result.passed()).hasSize(11);
            assertThat(result.rejected()).hasSize(5);
        } finally { quotes.release.countDown(); }
    }

    @Test void noLocalDataMeansEveryContractStillGetsASeparateCheckInBoundedParallel() {
        var quotes = new Quotes();
        quotes.release.countDown();
        var input=sample(20);
        var result=new OrderBookPrefilter(quotes).apply(input,ScanContext.unbounded("cold"));
        assertThat(quotes.sent.get()).isEqualTo(20);
        assertThat(quotes.peak.get()).isBetween(1,4);
        assertThat(result.books()).hasSize(20);
        assertThat(result.passed()).hasSize(19);
        assertThat(result.rejected()).hasSize(1);
    }
}

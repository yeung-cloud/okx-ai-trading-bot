package com.example.quant.agent.platform;

import com.example.quant.agent.platform.SingleSymbolEventDispatch.PaperQuote;
import com.example.quant.agent.platform.SingleSymbolEventDispatch.Route;
import com.example.quant.agent.platform.SingleSymbolEventDispatch.Work;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore.PriceObservation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class SingleSymbolPaperReceiptTest {
    private static final Instant NOW = Instant.parse("2026-09-01T00:00:00Z");
    private static final String ETH = "ETH-USDT-SWAP";
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final CountDownLatch resume = new CountDownLatch(1);
    private final LinkedBlockingQueue<Work> running = new LinkedBlockingQueue<>();
    private final AtomicInteger lookups = new AtomicInteger();
    private final AtomicInteger overflow = new AtomicInteger();
    private final AtomicInteger unknown = new AtomicInteger();
    private final TradingAgentEntity agent = SingleSymbolEventDispatchTest.agent(1L, "one", TradingAgentRunMode.PAPER);
    private SingleSymbolEventDispatch dispatch;

    private Work start(boolean held) throws InterruptedException {
        if (held) agent.setActivePositionSide("long");
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) {
                if ("single_paper_quote_overflow".equals(code)) overflow.incrementAndGet();
                if ("single_paper_quote_unknown".equals(code)) unknown.incrementAndGet();
            }
        });
        dispatch = new SingleSymbolEventDispatch(pulse, null, work -> {
            running.add(work);
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timer did not resume");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, event -> {
            lookups.incrementAndGet();
            var value = SingleSymbolEventDispatch.price(event);
            if (value.signum() <= 0) throw new IllegalArgumentException("invalid price");
            return new PaperQuote(event.receivedAt(), new PriceObservation(value, event.eventTime()));
        });
        dispatch.refresh(List.of(agent), NOW);
        var work = running.poll(2, TimeUnit.SECONDS);
        assertThat(work).isNotNull();
        return work;
    }

    @AfterEach void release() {
        resume.countDown();
        if (dispatch != null) dispatch.close();
    }

    private void tick(int offset, int last) {
        var at = NOW.plusMillis(offset);
        var value = BigDecimal.valueOf(last);
        pulse.market(new MarketEvent.TickEvent(ETH, value, value, value, BigDecimal.ONE, at, at));
    }

    @Test void onlyTheRightPositionAndEpochCanCollectReceiptsAndOnlyOnce() throws Exception {
        var timer = start(true);
        tick(1, 100);
        tick(2, 100);
        var other = SingleSymbolEventDispatchTest.agent(2L, "one", TradingAgentRunMode.PAPER);
        other.setActivePositionSide("long");
        assertThat(dispatch.pendingPaperQuotes(new Work(Route.of(other, null), timer.trigger(), true, 0))).isEmpty();
        agent.setVersionNo(agent.getVersionNo() + 1);
        assertThat(dispatch.pendingPaperQuotes(new Work(Route.of(agent, null), timer.trigger(), true, 0))).isEmpty();
        pulse.marketTrust(ETH, false, "sequence");
        tick(3, 101);
        pulse.marketTrust(ETH, true, null);
        tick(4, 102);
        var recovered = new Work(timer.route(), timer.trigger(), true, pulse.marketVersion(ETH));
        assertThat(dispatch.pendingPaperQuotes(recovered)).extracting(PaperQuote::receivedAt).containsExactly(NOW.plusMillis(4));
        assertThat(dispatch.pendingPaperQuotes(recovered)).isEmpty();
        assertThat(dispatch.pendingPaperQuotes(timer)).extracting(PaperQuote::receivedAt)
                .containsExactly(NOW.plusMillis(1), NOW.plusMillis(2));
        assertThat(lookups.get()).isEqualTo(3);
    }

    @Test void aBadReceiptIsReportedWithoutPreventingTheNextProtectionCheck() throws Exception {
        var timer = start(true);
        tick(1, 0);
        tick(2, 99);
        pulse.market(new MarketEvent.MarkEvent(ETH, BigDecimal.TEN, NOW, NOW));
        assertThat(unknown.get()).isOne();
        assertThat(lookups.get()).isEqualTo(2);
        assertThat(dispatch.pendingPaperQuotes(timer)).extracting(PaperQuote::receivedAt).containsExactly(NOW.plusMillis(2));
    }

    @Test void continuouslyWideningPricesCannotGrowTheBufferIndefinitely() throws Exception {
        var timer = start(true);
        for (int i = 1; i <= 3000; i++) tick(i, i);
        assertThat(lookups.get()).isEqualTo(3000);
        assertThat(overflow.get()).isEqualTo(3000 - 2048);
        var receipts = dispatch.pendingPaperQuotes(timer);
        assertThat(receipts).hasSize(2048 + 128);
        assertThat(receipts).extracting(PaperQuote::receivedAt).contains(NOW.plusMillis(1), NOW.plusMillis(3000));
    }

    @ParameterizedTest
    @CsvSource({"AUTO,true", "AUTO,false", "PAPER,false"})
    void exchangeTradingAndFlatEntriesSkipSimulatedPriceLookups(TradingAgentRunMode mode, boolean held) throws Exception {
        agent.setRunMode(mode);
        var timer = start(held);
        tick(1, 103);
        assertThat(lookups.get()).isZero();
        assertThat(dispatch.pendingPaperQuotes(timer)).isEmpty();
    }
}

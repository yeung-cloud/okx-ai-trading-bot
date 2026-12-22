package com.example.quant.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.event.MarketEventSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ClosedCandleScanDispatchTest {
    private static final Instant CLOSE = Instant.parse("2026-12-21T12:15:00Z");
    private static final String BTC = "BTC-USDT-SWAP";
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final RealtimeProperties realtime = new RealtimeProperties();
    private final MarketEventSource source = mock(MarketEventSource.class);
    private final ContractMarketScanTask task = mock(ContractMarketScanTask.class);

    private ClosedCandleScanDispatch listener() {
        var contract = new ContractProperties(
                true, "OKX", 60, "SWAP", "USDT", null, null, null, null, 0, null, null, null, null, null, false);
        var listener = new ClosedCandleScanDispatch(source, task, pulse, realtime, contract, new AgentProperties(),
                Clock.fixed(CLOSE.plusMillis(120), ZoneOffset.UTC));
        listener.start();
        return listener;
    }

    @Test void disabledByDefaultAndNeverStartsANewSocketClient() {
        try (var ignored = listener()) { verifyNoInteractions(source); }
        verifyNoInteractions(source);
    }

    @Test void onlyOneFreshConfirmedFiveMinuteCloseMayWakeTheFullScanAndItNeverRunsOnTheReader() throws Exception {
        realtime.ws().setEnabled(true);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var wake = new AtomicReference<ClosedCandleScanDispatch.Wake>();
        var worker = new AtomicReference<Thread>();
        doAnswer(call -> {
            wake.set(call.getArgument(0));
            worker.set(Thread.currentThread());
            entered.countDown();
            release.await(3, TimeUnit.SECONDS);
            return null;
        }).when(task).afterClose(any());
        try (var live = listener()) {
            verify(source).subscribe(BTC, live);
            live.onEvent(bar(CLOSE, false));
            live.onEvent(bar(CLOSE.minusSeconds(60), true));
            live.onEvent(bar(CLOSE.minusSeconds(300), true));
            live.onEvent(bar(CLOSE.plusSeconds(300), true));
            pulse.marketTrust(BTC, false, "SEQUENCE_GAP");
            live.onEvent(bar(CLOSE, true));
            verifyNoInteractions(task);
            pulse.marketTrust(BTC, true, null);
            live.onEvent(bar(CLOSE, true));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.get()).isNotSameAs(Thread.currentThread());
            assertThat(wake.get().closedAt()).isEqualTo(CLOSE);
            assertThat(wake.get().valid()).isTrue();
            for (int i = 0; i < 200; i++) live.onEvent(bar(CLOSE, true));
            pulse.marketTrust(BTC, false, "DISCONNECTED");
            pulse.marketTrust(BTC, true, null);
            assertThat(wake.get().valid()).isFalse();
            live.onEvent(bar(CLOSE, true));
            release.countDown();
        } finally { release.countDown(); }
        verify(task).afterClose(any());
        verify(source).unsubscribe(eq(BTC), any());
        verify(source, never()).stop();
    }

    private static MarketEvent.CandleEvent bar(Instant close, boolean confirmed) {
        return new MarketEvent.CandleEvent(BTC, "1m", close.minusSeconds(60), BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE, confirmed, close, close.plusMillis(100));
    }
}

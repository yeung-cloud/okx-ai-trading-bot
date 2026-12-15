package com.example.quant.pit;

import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import com.example.quant.replay.ReplayMarketEventSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PointInTimeTest {
    private static final Instant OPEN = Instant.parse("2025-01-01T12:00:00Z");
    private static final Instant CLOSE = OPEN.plusSeconds(60);

    private static CandleEvent bar(String period, boolean confirmed, Instant received) {
        return new CandleEvent("TEST", period, OPEN, BigDecimal.ONE, BigDecimal.TEN,
                BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, confirmed, OPEN, received);
    }

    @Test
    void frozenClosedViewChecksPeriodConfirmationAndArrival() {
        var input = new ArrayList<>(List.of(bar("1m", true, OPEN), bar("1m", false, OPEN),
                bar("1m", true, CLOSE.plusSeconds(3)), bar("1H", true, OPEN)));
        assertTrue(new PitCandleView(CLOSE.minusNanos(1), input).closed().isEmpty());
        var view = new PitCandleView(CLOSE, input);
        input.clear();
        assertEquals(1, view.closed().size());
        assertEquals(CLOSE, view.closed().get(0).eventTime());
        assertThrows(UnsupportedOperationException.class, () -> view.closed().clear());
    }

    @Test
    void eventsUseStrictBoundary() {
        assertFalse(Visibility.visibleBefore(CLOSE, CLOSE));
        assertFalse(Visibility.visibleBefore(CLOSE.plusNanos(1), CLOSE));
        assertTrue(Visibility.visibleBefore(CLOSE, CLOSE.plusNanos(1)));
    }

    @Test
    void replayAdvancesInjectedClockBeforeDispatchAndRejectsRewind() {
        ReplayClock clock = new ReplayClock(OPEN);
        PointInTimeClock reader = clock;
        var observed = new ArrayList<Instant>();
        var source = new ReplayMarketEventSource(List.of(bar("1H", true, OPEN), bar("1m", true, OPEN)));
        source.subscribe("TEST", event -> observed.add(reader.now()));
        source.start(clock);
        assertEquals(List.of(CLOSE, Instant.parse("2025-01-01T13:00:00Z")), observed);
        assertThrows(IllegalArgumentException.class, () -> clock.advanceTo(OPEN));
    }
}

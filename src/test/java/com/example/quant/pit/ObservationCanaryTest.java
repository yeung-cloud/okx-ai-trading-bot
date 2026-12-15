package com.example.quant.pit;

import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import com.example.quant.replay.ReplayMarketEventSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import static org.junit.jupiter.api.Assertions.*;

class ObservationCanaryTest {
    private static final Instant OPEN = Instant.parse("2025-01-01T12:00:00Z");
    private static final Instant CUT = OPEN.plusSeconds(90);
    private record Observation(Instant dispatched, CandleEvent bar) {}

    private static CandleEvent candle(long offset, long price, long received) {
        var start = OPEN.plusSeconds(offset);
        return new CandleEvent("BTC", "1m", start, BigDecimal.TEN, BigDecimal.valueOf(100), BigDecimal.ONE,
                BigDecimal.valueOf(price), BigDecimal.TEN, true, start, OPEN.plusSeconds(received));
    }

    private static List<CandleEvent> input(boolean poison, long delayedPrice) {
        return List.of(candle(-60, delayedPrice, 95), // 早已收盘，切点后才收到
                candle(0, 10, 0), candle(60, poison ? 88 : 11, 60), candle(120, poison ? 99 : 12, 120));
    }

    private static List<Observation> prefix(List<CandleEvent> input, Instant cut, boolean leak) {
        List<Observation> trace = new ArrayList<>();
        var clock = new ReplayClock(Instant.MIN);
        if (leak) {
            // 负对照：故意忽略收盘与到达时刻，在开盘直接派发完整终值。
            for (var bar : input) {
                clock.advanceTo(bar.openTime());
                if (clock.now().isBefore(cut)) trace.add(new Observation(clock.now(), bar));
            }
        } else {
            var source = new ReplayMarketEventSource(input);
            source.subscribe("BTC", event -> {
                if (clock.now().isBefore(cut)) trace.add(new Observation(clock.now(), (CandleEvent) event));
            });
            source.start(clock);
        }
        return trace;
    }

    @Test void detectsOpenDispatch() {
        var before = prefix(input(false, 9), CUT, true);
        var after = prefix(input(true, 9), CUT, true);
        var error = assertThrows(AssertionFailedError.class, () -> assertIterableEquals(before, after));
        assertTrue(error.getMessage().contains("index [2]"), error::getMessage);
        assertEquals(OPEN.plusSeconds(60), after.get(2).dispatched());
    }

    @Test void replayPrefixSurvivesDelayedAndUnclosedFinals() {
        var before = prefix(input(false, 9), CUT, false);
        assertEquals(List.of(OPEN.plusSeconds(60)), before.stream().map(Observation::dispatched).toList());
        assertEquals(BigDecimal.TEN, before.get(0).bar().close());
        assertIterableEquals(before, prefix(input(true, 77), CUT, false));
        var complete = prefix(input(true, 77), OPEN.plusSeconds(181), false);
        assertEquals(List.of(60L, 95L, 120L, 180L),
                complete.stream().map(o -> o.dispatched().getEpochSecond() - OPEN.getEpochSecond()).toList());
        assertNotEquals(prefix(input(false, 9), OPEN.plusSeconds(181), false), complete);
    }
}

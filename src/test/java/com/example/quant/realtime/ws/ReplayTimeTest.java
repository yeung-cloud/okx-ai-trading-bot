package com.example.quant.realtime.ws;

import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.replay.ReplayMarketEventSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ReplayTimeTest {
    private static final Instant OPEN = Instant.parse("2025-01-01T12:00:00Z");
    private static final Instant CLOSE = Instant.parse("2025-01-01T12:01:00Z");
    private static final String SYMBOL = "BTC-USDT-SWAP";

    private static List<MarketEvent> collect(ReplayMarketEventSource source) {
        var events = new ArrayList<MarketEvent>();
        source.subscribe(SYMBOL, events::add);
        source.start();
        return events;
    }

    private static CandleEvent candle(String period, boolean confirmed, BigDecimal volume) {
        return new CandleEvent(SYMBOL, period, OPEN, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ONE, BigDecimal.TEN, volume, confirmed, OPEN, OPEN);
    }

    @Test
    void normalizesBeforeSortingAndPreservesNonCandles() {
        var mark = new MarketEvent.MarkEvent(SYMBOL, BigDecimal.TEN, OPEN.plusSeconds(30), OPEN.plusSeconds(30));
        var events = collect(new ReplayMarketEventSource(List.of(
                candle("5m", true, BigDecimal.ZERO), mark, candle("1m", true, BigDecimal.TEN))));
        assertEquals(List.of(mark.eventTime(), CLOSE, Instant.parse("2025-01-01T12:05:00Z")),
                events.stream().map(MarketEvent::eventTime).toList());
        assertSame(mark, events.get(0));
        assertEquals(CLOSE, events.get(1).receivedAt());
    }

    @Test
    void incompleteOrUnknownBarsNeverBecomeFinal() {
        assertTrue(collect(new ReplayMarketEventSource(List.of(
                candle("1m", false, BigDecimal.TEN), candle("1m", true, null),
                candle("unknown", true, BigDecimal.TEN)))).isEmpty());
    }

    @Test
    void csvRequiresConfirmationWhenDeclared(@TempDir Path dir) throws Exception {
        var path = dir.resolve("bars.csv");
        Files.writeString(path, """
                symbol,openTime,open,high,low,close,volume,confirmed
                BTC-USDT-SWAP,2025-01-01T12:00:00Z,100,102,99,101,10,1
                BTC-USDT-SWAP,2025-01-01T12:01:00Z,100,102,99,100,10,false
                BTC-USDT-SWAP,2025-01-01T12:02:00Z,100,102,99,100,10,
                BTC-USDT-SWAP,2025-01-01T12:03:00Z,100,102,99,100,,true
                """);
        var events = collect(ReplayMarketEventSource.fromCsv(path));
        assertEquals(1, events.size());
        assertEquals(CLOSE, events.get(0).eventTime());
    }

    @Test
    void csvRejectsMissingVolumeAndAmbiguousConfirmation(@TempDir Path dir) throws Exception {
        var path = dir.resolve("invalid.csv");
        for (String tail : List.of("confirmed", "volume,confirmed,confirm", "volume,volume,confirmed")) {
            Files.writeString(path, "symbol,openTime,open,high,low,close," + tail
                    + "\nBTC-USDT-SWAP,2025-01-01T12:00:00Z,100,102,99,101,0\n");
            assertThrows(java.io.IOException.class, () -> ReplayMarketEventSource.fromCsv(path), tail);
        }
    }

    @Test
    void futureCsvCloseCannotChangePrefix(@TempDir Path dir) throws Exception {
        var path = dir.resolve("history.csv");
        String rows = """
                symbol,openTime,open,high,low,close,volume
                BTC-USDT-SWAP,2025-01-01T12:00:00Z,100,102,99,101,10
                BTC-USDT-SWAP,2025-01-01T12:01:00Z,100,102,99,%s,10
                """;
        for (String future : List.of("100", "102")) {
            Files.writeString(path, rows.formatted(future));
            var prefix = collect(ReplayMarketEventSource.fromCsv(path)).stream()
                    .filter(e -> e.eventTime().isBefore(Instant.parse("2025-01-01T12:01:30Z"))).toList();
            assertEquals(1, prefix.size());
            assertEquals(CLOSE, prefix.get(0).eventTime());
            assertEquals(CLOSE, prefix.get(0).receivedAt());
            assertEquals(new BigDecimal("101"), ((CandleEvent) prefix.get(0)).close());
        }
    }

    @Test
    void replayNeverBackdatesDelayedWsConfirmation() {
        Instant arrival = Instant.parse("2025-01-01T12:01:03Z");
        var ws = new OkxRealtimeMarketWebSocketClient(null, null, new InMemoryMarketStateStore(),
                null, null, new SimpleMeterRegistry(), null, Clock.fixed(arrival, ZoneOffset.UTC));
        var frames = new ArrayList<MarketEvent>();
        ws.subscribe(SYMBOL, frames::add);
        try {
            ws.handleRawMessage("business", """
                    {"arg":{"channel":"candle1m","instId":"BTC-USDT-SWAP"},
                     "data":[["1735732800000","100","102","99","101","10","0","0","1"]]}
                    """);
        } finally {
            ws.stop();
        }
        var frame = (CandleEvent) frames.get(0);
        assertEquals(OPEN, frame.openTime());
        assertEquals(arrival, frame.eventTime());
        assertEquals(new BigDecimal("101"), frame.close());
        assertEquals(frames, collect(new ReplayMarketEventSource(frames)));
        var delayed = new CandleEvent(SYMBOL, "1m", OPEN, frame.open(), frame.high(), frame.low(),
                frame.close(), frame.volume(), true, CLOSE, arrival);
        assertEquals(frames, collect(new ReplayMarketEventSource(List.of(delayed))));
    }
}

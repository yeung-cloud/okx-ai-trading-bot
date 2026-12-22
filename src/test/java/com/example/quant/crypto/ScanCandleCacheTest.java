package com.example.quant.crypto;

import com.example.quant.crypto.dto.ContractCandle;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScanCandleCacheTest {
    private static final Instant FIVE = Instant.parse("2026-12-21T12:15:00Z");
    private static final String BTC = "BTC-USDT-SWAP";
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final OkxRestClient client = mock(OkxRestClient.class);
    private final OkxMarketService market = new OkxMarketService(client);
    private final AtomicInteger calls = new AtomicInteger();
    private final com.example.quant.latency.ExecutionPulse pulse = new com.example.quant.latency.ExecutionPulse();
    private final ScanCandleCache cache = new ScanCandleCache(market,
            new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.DEMO,true,60,false), pulse);

    private void sync(Instant at) {
        when(client.marketTimeWindow()).thenReturn(new OkxRestClient.TimeRange(at.minusMillis(30), at.plusMillis(30)));
    }

    @Test void uncertainBoundariesMissingClocksReconnectsAndNewBarsUseActualReads() {
        var next = FIVE.plusSeconds(300);
        var first = data(FIVE, 300, 5);
        var fresh = data(next, 300, 5);
        when(client.publicGet(anyString(), eq(TIMEOUT))).thenReturn(first, first, first, first, first, fresh);
        sync(FIVE.plusSeconds(1));
        for (int i = 0; i < 2; i++) cache.candles(BTC,"5m",5,TIMEOUT);
        verify(client).publicGet(anyString(),eq(TIMEOUT));
        pulse.marketTrust(BTC, false, "DISCONNECTED");
        cache.candles(BTC,"5m",5,TIMEOUT);
        pulse.marketTrust(BTC,true,null);
        cache.candles(BTC,"5m",5,TIMEOUT);
        when(client.marketTimeWindow()).thenReturn(null);
        cache.candles(BTC,"5m",5,TIMEOUT);
        sync(next);
        cache.candles(BTC,"5m",5,TIMEOUT);
        sync(next.plusSeconds(1));
        var rows = cache.candles(BTC,"5m",5,TIMEOUT);
        assertThat(rows.get(3).timestamp()).isEqualTo(FIVE);
        verify(client,times(6)).publicGet(anyString(),eq(TIMEOUT));
    }

    @Test void gapsShortResponsesAndUnusableVolumesAreNeverReused() {
        var gap = data(FIVE,300,5);
        ((com.fasterxml.jackson.databind.node.ArrayNode)gap.path("data").path(2))
                .set(0, gap.path("data").path(1).path(0));
        var partial = data(FIVE,300,4);
        var malformed = data(FIVE,300,5);
        ((com.fasterxml.jackson.databind.node.ArrayNode)malformed.path("data").path(1)).set(5,"");
        var valid = data(FIVE,300,5);
        when(client.publicGet(anyString(),eq(TIMEOUT))).thenReturn(gap,partial,malformed,valid);
        sync(FIVE.plusSeconds(1));
        for (int i=0; i<5; i++) cache.candles(BTC,"5m",5,TIMEOUT);
        verify(client,times(4)).publicGet(anyString(),eq(TIMEOUT));
    }

    @Test void separateOwnersEnvironmentsAndDirectLiveVerificationNeverShareAScanRead() {
        sync(FIVE.plusSeconds(1));
        when(client.publicGet(anyString(),eq(TIMEOUT))).thenReturn(data(FIVE,300,5));
        var other = new ScanCandleCache(market,
                new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.LIVE,true,60,false),
                new com.example.quant.latency.ExecutionPulse());
        for (var owner : List.of("A","B","A")) {
            com.example.quant.auth.AuthUserContext.runAs(owner, () -> cache.candles(BTC,"5m",5,TIMEOUT));
        }
        com.example.quant.auth.AuthUserContext.runAs("A", () -> other.candles(BTC,"5m",5,TIMEOUT));
        cache.candles(BTC,"5m",5,TIMEOUT);
        market.candles(BTC,"5m",5,TIMEOUT);
        market.candles(BTC,"5m",5,TIMEOUT);
        verify(client,times(6)).publicGet(anyString(),eq(TIMEOUT));
    }

    @Test void aLongerIntervalIsStillRefreshedWithinFiveMinutesAndAtTheUtcPlusEightDayBoundary() {
        var day = Instant.parse("2026-12-20T16:00:00Z");
        var end = day.plusSeconds(86400);
        when(client.publicGet(anyString(),eq(TIMEOUT)))
                .thenReturn(data(day,86400,5),data(day,86400,5),data(day,86400,5),data(end,86400,5));
        sync(day.plusSeconds(1));
        cache.candles(BTC,"1D",5,TIMEOUT);
        sync(day.plusSeconds(290));
        cache.candles(BTC,"1D",5,TIMEOUT);
        sync(day.plusSeconds(302));
        cache.candles(BTC,"1D",5,TIMEOUT);
        sync(end.minusSeconds(3));
        cache.candles(BTC,"1D",5,TIMEOUT);
        sync(end.plusSeconds(1));
        var rows = cache.candles(BTC,"1D",5,TIMEOUT);
        assertThat(rows.get(3).timestamp()).isEqualTo(day);
        verify(client,times(4)).publicGet(anyString(),eq(TIMEOUT));
    }

    @Test void fourPointInTimeWindowsNeedOnlyOneRequestEachAndReturnTheIdenticalBars() {
        sync(FIVE.plusSeconds(1));
        var frames = java.util.Map.of(
                "5m", data(FIVE, 300, 260),
                "1H", data(FIVE.minusSeconds(900), 3600, 72),
                "4H", data(FIVE.minusSeconds(900), 14400, 60),
                "1D", data(Instant.parse("2026-12-20T16:00:00Z"), 86400, 30));
        when(client.publicGet(anyString(), eq(TIMEOUT))).thenAnswer(call -> {
            String path = call.getArgument(0);
            calls.incrementAndGet();
            Thread.sleep(25);
            return frames.get(path.split("bar=")[1].split("&")[0]);
        });
        List<List<ContractCandle>> first = null;
        for (int i = 0; i < 4; i++) {
            long start = System.nanoTime();
            List<List<ContractCandle>> result = windows();
            System.out.printf("SIM_CANDLES round=%d elapsed_ns=%d calls_total=%d%n", i, System.nanoTime()-start, calls.get());
            if (first == null) first = result;
            else assertThat(result).isEqualTo(first);
        }
        assertThat(first.stream().map(List::size)).containsExactly(259, 71, 59, 29);
        assertThat(calls).hasValue(4);
    }

    private List<List<ContractCandle>> windows() {
        return List.of(cache.candles(BTC, "5m", 260, TIMEOUT), cache.candles(BTC, "1H", 72, TIMEOUT),
                cache.candles(BTC, "4H", 60, TIMEOUT), cache.candles(BTC, "1D", 30, TIMEOUT));
    }

    private static ObjectNode data(Instant current, int seconds, int count) {
        var object = new ObjectMapper().createObjectNode().put("code", "0");
        var rows = object.putArray("data");
        for (int i=0; i<count; i++) rows.addArray().add(Long.toString(current.minusSeconds((long)i*seconds).toEpochMilli()))
                .add("101").add("103").add("100").add("102").add("10").add("0").add("0").add(i==0 ? "0" : "1");
        return object;
    }
}

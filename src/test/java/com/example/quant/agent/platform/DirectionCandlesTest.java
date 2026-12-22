package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DirectionCandlesTest {
    private final OkxMarketService market = mock(OkxMarketService.class);
    private final DirectionCandles cache = new DirectionCandles(market);

    @ParameterizedTest @CsvSource({"4H,14400,600", "15m,900,120"})
    void cachesEachTimeframeUntilItsOwnTtlAndRejectsStaleDataOnRefresh(String bar, int step, int ttl) {
        Instant bucket = Instant.parse("2025-09-12T12:00:00Z");
        var completed = candle(bucket.minusSeconds(step));
        when(market.candles(eq("TEST"), eq(bar), anyInt(), any(Duration.class)))
                .thenReturn(List.of(completed)).thenThrow(new IllegalStateException("offline"));
        assertThat(cache.get("TEST", bar, bucket)).containsExactly(completed);
        assertThat(cache.get("TEST", bar, bucket.plusSeconds(ttl - 1))).containsExactly(completed);
        verify(market, times(1)).candles(eq("TEST"), eq(bar), anyInt(), any(Duration.class));
        assertThat(cache.get("TEST", bar, bucket.plusSeconds(ttl))).isEmpty();
        verify(market, times(2)).candles(eq("TEST"), eq(bar), anyInt(), any(Duration.class));
    }

    @Test void usesOnlyContiguousConfirmedBarsAndCannotReuseOldBucketAtNewClose() {
        Instant bucket = Instant.parse("2025-09-12T12:00:00Z");
        var latest = candle(bucket.minusSeconds(300));
        var earlier = candle(bucket.minusSeconds(600));
        var stale = candle(bucket.minusSeconds(1200));
        when(market.candles(eq("TEST"), eq("5m"), anyInt(), any(Duration.class)))
                .thenReturn(List.of(latest, candle(bucket), earlier, earlier, stale))
                .thenReturn(List.of(latest));
        assertThat(cache.get("TEST", "5m", bucket.plusSeconds(299))).containsExactly(earlier, latest);
        assertThat(cache.cached("TEST", "5m", bucket.plusSeconds(298))).isEmpty();
        assertThat(cache.cached("TEST", "5m", bucket.plusSeconds(299))).containsExactly(earlier, latest);
        assertThat(cache.get("TEST", "5m", bucket.plusSeconds(300))).isEmpty();
    }

    private static ContractCandle candle(Instant timestamp) {
        return new ContractCandle(timestamp, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ONE);
    }
}

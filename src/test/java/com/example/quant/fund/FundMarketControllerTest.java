package com.example.quant.fund;

import static org.junit.jupiter.api.Assertions.*;
import com.example.quant.crypto.dto.ContractCandle;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class FundMarketControllerTest {
    // Public OKX BTC-USDT-SWAP 1H, confirm=1. Independent Python snapshot at 2026-12-14T02:00Z.
    @Test void confirmedHoursMatchResearchAndRejectGaps() throws Exception {
        try (var r = new BufferedReader(new InputStreamReader(getClass().getResourceAsStream(
                "/fund-btc-1h-20261214.csv"), StandardCharsets.UTF_8))) {
            var bars = r.lines().skip(1).map(line -> {
                String[] a = line.split(",");
                return new ContractCandle(Instant.ofEpochMilli(Long.parseLong(a[0])), new BigDecimal(a[1]),
                        new BigDecimal(a[2]), new BigDecimal(a[3]), new BigDecimal(a[4]), new BigDecimal(a[5]));
            }).toList();
            Instant cutoff = Instant.parse("2026-12-14T02:00:00Z");
            var reading = FundMarketController.classify("BTC-USDT-SWAP", bars, cutoff);
            assertEquals("ranging", reading.confirmed());
            assertEquals("calm", reading.candidate());
            assertEquals(1, reading.streak());
            assertEquals(0.3979, reading.efficiency12h(), .0001);
            assertEquals(0.8567, reading.amplitudeRatio(), .0001);
            assertThrows(IllegalArgumentException.class, () -> FundMarketController.classify(
                    "BTC-USDT-SWAP", bars.subList(0, bars.size()-1), cutoff));
        }
    }
}

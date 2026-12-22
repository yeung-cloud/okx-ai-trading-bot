package com.example.quant.agent.platform;

import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class SingleSymbolMarketRulesTest {
    private static final Instant NOW = Instant.parse("2026-08-14T00:00:00Z");
    private static final BigDecimal PRICE = BigDecimal.valueOf(100);

    private static List<ContractCandle> fiveMinutes(int count) {
        var bars = new ArrayList<ContractCandle>();
        for (int i = count; i >= 1; i--) bars.add(bar(i, PRICE));
        return bars;
    }

    private static ContractCandle bar(int ago, BigDecimal price) {
        return new ContractCandle(NOW.minusSeconds(300L * ago), price, price, price, price, BigDecimal.ONE);
    }

    private static CandleEvent minute(int ago, Instant received) {
        var start = NOW.minusSeconds(60L * ago);
        return new CandleEvent("ETH-USDT-SWAP", "1m", start, PRICE, PRICE, PRICE, PRICE, BigDecimal.ONE,
                true, start.plusSeconds(60), received);
    }

    @ParameterizedTest @CsvSource({"long,95", "short,105"})
    void reversalNeedsAllTwentyRecentConsecutiveFiveMinuteBarsAndAlignedFifteenMinuteMove(
            String position, BigDecimal live) {
        var bars = fiveMinutes(20);
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, bars, List.of(), NOW)).isTrue();
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, bars, List.of(), NOW.plusSeconds(299))).isTrue();
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, bars, List.of(), NOW.plusSeconds(300))).isFalse();
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, fiveMinutes(19), List.of(), NOW)).isFalse();
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, fiveMinutes(6), List.of(), NOW)).isFalse();
        var gap = fiveMinutes(30);
        gap.remove(18);
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, gap, List.of(), NOW)).isFalse();
        bars.set(17, bar(3, live));
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal(position, live, bars, List.of(), NOW)).isFalse();
    }

    @Test void currentOrDuplicateOrLateMinutesCannotStandInForAClosedFiveMinuteBar() {
        var rest = fiveMinutes(20);
        rest.remove(19);
        var recent = new ArrayList<CandleEvent>();
        for (int i = 5; i >= 2; i--) recent.add(minute(i, NOW));
        recent.add(minute(2, NOW));
        recent.add(minute(0, NOW));
        recent.add(minute(1, NOW.plusSeconds(1)));
        assertThat(SingleSymbolMarketRules.closed5mBars(rest, recent, NOW)).isEmpty();
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal("long", BigDecimal.TEN, rest, recent, NOW)).isFalse();
        var full = SingleSymbolMarketRules.closed5mBars(rest, recent, NOW.plusSeconds(1));
        assertThat(full).hasSize(20);
        assertThat(full.get(19)).containsExactly(100, 100, 100, 100, 5);
        assertThat(SingleSymbolMarketRules.hasConfirmedReversal("long", BigDecimal.TEN, rest, recent, NOW.plusSeconds(1))).isTrue();
    }
}

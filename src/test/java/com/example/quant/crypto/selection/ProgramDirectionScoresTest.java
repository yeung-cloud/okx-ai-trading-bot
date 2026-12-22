package com.example.quant.crypto.selection;

import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.crypto.dto.ContractKlineAnalysis;
import com.example.quant.crypto.provider.dto.FundingHistorySnapshot;
import com.example.quant.crypto.provider.dto.FundingTrend;
import com.example.quant.crypto.provider.DataQuality;
import com.example.quant.crypto.provider.dto.OpenInterestHistorySnapshot;
import com.example.quant.crypto.provider.dto.RelativeStrengthSnapshot;
import com.example.quant.market.DirectionBias;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

class ProgramDirectionScoresTest {
    private static final Instant NOW = Instant.parse("2026-08-14T00:00:00Z");
    private static final String SYMBOL = "BTC-USDT-SWAP";

    private static ContractCandidate candidate(DirectionBias original, ContractKlineAnalysis kline) {
        return new ContractCandidate(null, SYMBOL, "BTC", "USDT", BigDecimal.TEN, BigDecimal.ONE.negate(),
                null, null, null, null, null, null, original, null, 90, null, null, null, null, 3,
                null, null, null, null, null, null, null, null, List.of(), List.of(), NOW,
                null, "AUTO_TRADE_ALLOWED", "MARKET", null, null, null, null, null, kline, null);
    }

    private static ContractKlineAnalysis structure(String trend, String name, List<ContractCandle> bars) {
        return new ContractKlineAnalysis(trend, trend, trend, null, null, BigDecimal.valueOf(50),
                null, name, "READY", null, null, null, true, NOW.minusSeconds(300), null, null, bars);
    }

    @Test void missingFactorsProduceNoFabricatedScoresAndKeepTheOriginalDirection() {
        var scores = ProgramDirectionScores.evaluate(candidate(DirectionBias.BEARISH, null));
        assertThat(scores.longScore()).isNull();
        assertThat(scores.shortScore()).isNull();
        assertThat(scores.programSide()).isEqualTo("SHORT");
        assertThat(scores.preferredSide()).isEqualTo("SHORT");
        assertThat(scores.regime()).isEqualTo("UNKNOWN");
        assertThat(scores.factors()).isEmpty();
        assertThat(ProgramDirectionScores.evaluate(null).preferredSide()).isEqualTo("NONE");
    }

    @ParameterizedTest @CsvSource({"UP,LONG", "DOWN,SHORT"})
    void trendVotesUseTheSameKnownCandlesOnBothSidesWithoutRewritingTheSignal(String trend, String preferred) {
        var candidate = candidate(DirectionBias.BULLISH, structure(trend,
                "UP".equals(trend) ? "HIGHER_HIGH_HIGHER_LOW" : "LOWER_HIGH_LOWER_LOW", List.of()));
        var scores = ProgramDirectionScores.evaluate(candidate);
        assertThat(scores.regime()).isEqualTo("TREND");
        assertThat(scores.preferredSide()).isEqualTo(preferred);
        assertThat(scores.programSide()).isEqualTo("LONG");
        assertThat(candidate.trendDirection()).isEqualTo(DirectionBias.BULLISH);
        assertThat(scores.factors()).containsKeys("LONG_MARKET_STRUCTURE", "SHORT_MARKET_STRUCTURE");
        assertThat(ProgramDirectionScores.evaluate(candidate)).isEqualTo(scores);
    }

    @Test void rangeReclaimsRequireTheLastClosedCandleAndRespectTheDecisionBoundary() {
        var previous = bar(600, 100, 101, 96, 97);
        var reclaimed = bar(300, 96, 100, 95, 99);
        var candidate = candidate(DirectionBias.BEARISH, structure("NEUTRAL", "RANGE", List.of(previous, reclaimed)));
        var scores = ProgramDirectionScores.evaluate(candidate);
        assertThat(scores.regime()).isEqualTo("RANGE");
        assertThat(scores.preferredSide()).isEqualTo("LONG");
        assertThat(scores.programSide()).isEqualTo("SHORT");
        var future = ProgramDirectionScores.evaluate(candidate(DirectionBias.BEARISH,
                structure("NEUTRAL", "RANGE", List.of(previous, bar(0, 96, 100, 95, 99)))));
        assertThat(future.preferredSide()).isEqualTo("SHORT");
        assertThat(future.longScore()).isEqualByComparingTo(future.shortScore());
    }

    @Test void independentOiScoresAreNotComplementsAndFutureOrStaleInputsCannotChangeEitherSide() {
        var oi = new OpenInterestHistorySnapshot(SYMBOL, BigDecimal.TEN, null, null, new BigDecimal("0.2"), NOW, NOW, "test");
        var candidate = candidate(DirectionBias.BULLISH, null).withDerivatives(oi,
                funding(NOW, FundingHistorySnapshot.DataQuality.FRESH));
        var scores = ProgramDirectionScores.evaluate(candidate);
        assertThat(scores.longScore()).isEqualByComparingTo("45");
        assertThat(scores.shortScore()).isEqualByComparingTo("95");
        assertThat(scores.programSide()).isEqualTo("LONG");
        assertThat(scores.preferredSide()).isEqualTo("SHORT");
        var future = candidate.withDerivatives(oi, funding(NOW.plusSeconds(1), FundingHistorySnapshot.DataQuality.FRESH));
        assertThat(ProgramDirectionScores.evaluate(future).longScore()).isNull();
        var stale = candidate.withDerivatives(oi, funding(NOW, FundingHistorySnapshot.DataQuality.STALE));
        assertThat(ProgramDirectionScores.evaluate(stale).shortScore()).isNull();
    }

    @Test void relativeStrengthMustBeAvailableForThisSymbolAtTheDecisionTime() {
        var candidate = candidate(DirectionBias.BEARISH, null);
        var strength = candidate.withRelativeStrength(strength(SYMBOL, DataQuality.AVAILABLE, NOW));
        var scores = ProgramDirectionScores.evaluate(strength, NOW);
        assertThat(scores.longScore()).isEqualByComparingTo("100");
        assertThat(scores.shortScore()).isZero();
        assertThat(scores.programSide()).isEqualTo("SHORT");
        assertThat(scores.preferredSide()).isEqualTo("LONG");
        assertThat(ProgramDirectionScores.evaluate(strength, NOW.minusSeconds(1)).factors()).isEmpty();
        for (var unavailable : List.of(strength(SYMBOL, DataQuality.STALE, NOW),
                strength(SYMBOL, DataQuality.FRESH, NOW.plusSeconds(1)),
                strength(SYMBOL, DataQuality.FRESH, null),
                strength("ETH-USDT-SWAP", DataQuality.FRESH, NOW))) {
            var missing = ProgramDirectionScores.evaluate(candidate.withRelativeStrength(unavailable), NOW);
            assertThat(missing.factors()).isEmpty();
            assertThat(missing.preferredSide()).isEqualTo("SHORT");
        }
    }

    private static RelativeStrengthSnapshot strength(String symbol, DataQuality quality, Instant at) {
        return new RelativeStrengthSnapshot(symbol, null, null, null, null, null, null, null, null, null,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, quality, at);
    }

    private static ContractCandle bar(int ago, int open, int high, int low, int close) {
        return new ContractCandle(NOW.minusSeconds(ago), BigDecimal.valueOf(open), BigDecimal.valueOf(high),
                BigDecimal.valueOf(low), BigDecimal.valueOf(close), BigDecimal.ONE);
    }

    private static FundingHistorySnapshot funding(Instant fetched, FundingHistorySnapshot.DataQuality quality) {
        return new FundingHistorySnapshot(SYMBOL, BigDecimal.ZERO, null, 0, FundingTrend.STABLE,
                false, List.of(), quality, NOW, fetched, "test");
    }
}

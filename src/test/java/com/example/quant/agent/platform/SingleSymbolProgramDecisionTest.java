package com.example.quant.agent.platform;

import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.news.NewsGateResult;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolProgramDecisionTest {
    private static final Instant NOW = Instant.parse("2026-08-14T00:00:00Z");
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final DirectionalConfluenceScorer scorer = mock(DirectionalConfluenceScorer.class);
    private final SingleSymbolProgramDecision program =
            new SingleSymbolProgramDecision(scorer, null, true, false, false, true);

    private void assessment(MacroBias bias, String side, String rangeObservation, String longSkip, String shortSkip) {
        var structure = new DirectionalStructureAnalyzer.Result(bias, DirectionSetupType.NONE, "WAIT", true,
                false, 0.5, 0.0, 50.0, 0, 0, false, 0, false, false, false, false,
                bias == MacroBias.RANGE_BIAS, rangeObservation);
        var neutral = new NewsGateResult("NEUTRAL", 10, "", false);
        var longSide = new DirectionalConfluenceScorer.SideScore(neutral, "LONG".equals(side) ? 80 : 5, 0, 0, 0);
        var shortSide = new DirectionalConfluenceScorer.SideScore(neutral, "SHORT".equals(side) ? 80 : 5, 0, 0, 0);
        when(scorer.evaluate(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new DirectionalConfluenceScorer.Assessment(side, structure, longSide, shortSide, longSkip, shortSkip));
    }

    private SingleSymbolProgramDecision.Decision decide() {
        return program.evaluate(agent, SYMBOL, BigDecimal.valueOf(100), null, null, null, NOW);
    }

    @ParameterizedTest
    @CsvSource({"FOLLOW,BOTH,SHORT", "REVERSE,BOTH,SHORT", "REVERSE,LONG_ONLY,LONG", "FOLLOW,SHORT_ONLY,SHORT"})
    void unvalidatedRangeObservationAndOldModelModeCannotChangeProgramSide(
            AgentEntryDirection history, TradingAgentDirection preference, String expected) {
        agent.setEntryDirection(history);
        agent.setDirectionPreference(preference);
        assessment(MacroBias.RANGE_BIAS, "SHORT", "LONG", null, null);
        var result = decide();
        assertThat(result.direction()).isEqualTo(expected);
        assertThat(result.range()).isTrue();
        assertThat(result.rangeReversionMode()).isFalse();
        assertThat(result.reason()).contains("震荡", "LONG=15.0 vs SHORT=90.0");
        assertThat(agent.getEntryDirection()).isEqualTo(history);
    }

    @Test void failedDirectionReceiptBlocksOnlyThisAttemptAndRecoveryReevaluatesFreshData() {
        var repository = mock(DirectionSignalAuditRepository.class);
        when(repository.saveAndFlush(any(DirectionSignalAuditEntity.class))).thenThrow(new IllegalStateException("offline"))
                .thenAnswer(call -> call.getArgument(0));
        var guarded = new SingleSymbolProgramDecision(scorer, new DirectionSignalAuditService(repository, null, true),
                true, false, false, true);
        agent.setId(8L);
        assessment(MacroBias.RANGE_BIAS, "SHORT", "LONG", null, null);
        var denied = guarded.evaluate(agent, SYMBOL, BigDecimal.TEN, null, null, null, NOW);
        assertThat(denied.direction()).isNull();
        assertThat(denied.skip()).isEqualTo("SKIP_DIRECTION_AUDIT_UNAVAILABLE");
        assessment(MacroBias.RANGE_BIAS, "LONG", "SHORT", null, null);
        var after = guarded.evaluate(agent, SYMBOL, BigDecimal.TEN, null, null, null, NOW.plusSeconds(1));
        assertThat(after.direction()).isEqualTo("LONG");
    }

    @Test void missingStructureUsesTheOriginalProgramDirectionWithoutErasingHardGuards() {
        var original = SymbolProfile.classify(SYMBOL, BigDecimal.valueOf(100), null, null)
                .decideRuleDirection(TradingAgentDirection.BOTH, BigDecimal.valueOf(100), null);
        assessment(MacroBias.UNKNOWN, "SHORT", "WAIT", null, null);
        assertThat(decide().direction()).isEqualTo(original.direction());
        assessment(MacroBias.UNKNOWN, "SHORT", "WAIT", "SKIP_NEWS_VETO", null);
        assertThat(decide().direction()).isNull();
        assertThat(decide().skip()).isEqualTo("SKIP_NEWS_VETO");
    }

    @Test void forcedLongCannotSizeFromAStrongerShortEvenWhenTheScorerHonoursLongOnly() {
        agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
        var structure = new DirectionalStructureAnalyzer.Result(MacroBias.RANGE_BIAS,
                DirectionSetupType.NONE, "WAIT", true, false, 0.95);
        var neutral = new NewsGateResult("NEUTRAL", 10, "", false);
        var weak = new DirectionalConfluenceScorer.SideScore(neutral, 5, 0, 0, 0);
        var strong = new DirectionalConfluenceScorer.SideScore(neutral, 80, 0, 0, 0);
        when(scorer.evaluate(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new DirectionalConfluenceScorer.Assessment("LONG", structure, weak, strong, null, null));

        var result = decide();
        assertThat(result.direction()).isEqualTo("LONG");
        assertThat(result.riskMultiplier()).isEqualTo(0.3);
        assertThat(result.reason()).contains("模式=区间震荡").doesNotContain("趋势跟随");
    }

    @Test void opposingHistoricalPreferenceCannotBypassRulesOrForceAnOpening() {
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        assessment(MacroBias.BEAR_BIAS, "SHORT", "WAIT", null, "SKIP_COUNTER_4H");
        assertThat(decide().direction()).isNull();
        assertThat(decide().skip()).isEqualTo("SKIP_COUNTER_4H");
        agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
        assertThat(decide().direction()).isEqualTo("LONG");
        assertThat(decide().riskMultiplier()).isEqualTo(0.3);
        assertThat(decide().range()).isFalse();
    }

    @ParameterizedTest @CsvSource({"10,true","20,false"})
    void makerRuleUsesOnlyClosedCandles(int lastVolume, boolean maker) {
        assessment(MacroBias.BULL_BIAS, "LONG", "WAIT", null, null);
        var candles = mock(DirectionCandles.class);
        List<ContractCandle> bars = new ArrayList<>();
        var step = new BigDecimal("0.20");
        for (int i = 12; i >= 1; i--) {
            var close = BigDecimal.valueOf(100).subtract(step.multiply(BigDecimal.valueOf(i - 1L)));
            bars.add(new ContractCandle(NOW.minusSeconds(i * 300L), close.subtract(step), close, close.subtract(step),
                    close, BigDecimal.valueOf(i == 1 ? lastVolume : 10)));
        }
        when(candles.cached(SYMBOL, "5m", NOW)).thenReturn(bars);
        var result = program.evaluate(agent, SYMBOL, BigDecimal.valueOf(100), null, null, candles, NOW);
        assertThat(result.maker()).isEqualTo(maker);
        verify(candles, never()).get(any(), any(), any());
        var store = new InMemoryMarketStateStore();
        for (int i = 4; i >= 0; i--) {
            Instant open = NOW.minusSeconds(60L * i);
            Instant received = i == 2 ? NOW.plusSeconds(1) : open;
            store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", open, step, step, step, step, BigDecimal.ONE,
                    i != 3, received, received));
        }
        assertThat(SingleSymbolProgramDecision.closedMinutes(store.snapshot(SYMBOL), NOW))
                .extracting(MarketEvent.CandleEvent::openTime)
                .containsExactly(NOW.minusSeconds(240), NOW.minusSeconds(60));
    }
}

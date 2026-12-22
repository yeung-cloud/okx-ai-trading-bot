package com.example.quant.agent.platform;

import com.example.quant.crypto.provider.dto.OIDirection;
import com.example.quant.news.NewsDirectionGuard;
import com.example.quant.news.NewsGateResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DirectionalConfluenceScorerTest {
    final String symbol = "ETH-USDT-SWAP";
    final Instant now = Instant.parse("2026-11-19T12:00:00Z");
    final TradingAgentEntity agent = new TradingAgentEntity();
    final DirectionalStructureAnalyzer structures = mock(DirectionalStructureAnalyzer.class);
    final DirectionalFlowAndAnchorAnalyzer flows = mock(DirectionalFlowAndAnchorAnalyzer.class);
    final NewsDirectionGuard news = mock(NewsDirectionGuard.class);
    final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    final NewsGateResult neutral = new NewsGateResult("NEUTRAL", 10, "近2小时无相关新闻", false);
    final DirectionalFlowAndAnchorAnalyzer.Result flat = flow(false, null, null, false, false);

    @BeforeEach void market() {
        agent.setId(6L);
        agent.setUserName("alice");
        structure(MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", 0.5, true, false);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(flat, flat));
        when(news.compare(symbol, now, 0, 0)).thenReturn(new NewsDirectionGuard.Comparison(neutral, neutral, null));
    }

    private static DirectionalFlowAndAnchorAnalyzer.Result flow(boolean cvd, OIDirection oi, Boolean healthy,
                                                               boolean aligned, boolean vetoLong) {
        return new DirectionalFlowAndAnchorAnalyzer.Result(cvd, false, oi, healthy, aligned, aligned, vetoLong, false, 0, 0);
    }

    private void structure(MacroBias bias, DirectionSetupType setup, String side, double pos, boolean middle, boolean chop) {
        when(structures.analyze(symbol, 100, now)).thenReturn(
                new DirectionalStructureAnalyzer.Result(bias, setup, side, middle, chop, pos));
    }

    private DirectionalConfluenceScorer.Assessment evaluate(String rule, boolean strict) {
        return new DirectionalConfluenceScorer(structures, flows, news, trades, strict)
                .evaluate(agent, symbol, BigDecimal.valueOf(100), null, rule, now);
    }

    @ParameterizedTest
    @CsvSource({"true,3,true,false,24,SKIP_CHOP_REGIME,0.3", "false,2.21,true,false,24,SKIP_OVEREXTENDED,0.3",
            "false,2.2,true,false,24,SKIP_COUNTER_4H,0.3", "false,2.2,true,true,25,SKIP_WEAK_GAP,0.3",
            "false,0,false,false,44,SKIP_WEAK_GAP,0.3", "false,0,false,false,45,SKIP_WEAK_GAP,0.6",
            "false,0,false,false,59,SKIP_WEAK_GAP,0.6", "false,2.2,true,true,60,,1.0",
            "false,0,false,false,65,,1.0"})
    void p0GuardsAreSymmetricAndOrdered(boolean chop, double extension, boolean counter4h,
                                        boolean reclaim, int gap, String expected, double multiplier) {
        var scorer = new DirectionalConfluenceScorer(structures, flows, news, trades, false, true);
        for (boolean bullish : List.of(false, true)) {
            String side = bullish ? "LONG" : "SHORT";
            when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                    MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", false, false, .5, 0, 50,
                    bullish ? gap : 0, bullish ? 0 : gap, chop, bullish ? extension : -extension,
                    bullish && counter4h, !bullish && counter4h, bullish && reclaim, !bullish && reclaim));
            var result = scorer.evaluate(agent, symbol, BigDecimal.valueOf(100), null, side, now);
            assertThat(result.skipReason()).isEqualTo(expected);
            assertThat(result.confidenceMultiplier()).isEqualTo(multiplier);
        }
    }

    @ParameterizedTest
    @CsvSource({"LONG,BOTH,SHORT", "SHORT,BOTH,LONG", "LONG,LONG_ONLY,LONG", "SHORT,SHORT_ONLY,SHORT",
            "LONG,SHORT_ONLY,SHORT", "SHORT,LONG_ONLY,LONG", "WAIT,BOTH,LONG"})
    void flatRangeSkipsBothSidesAndPreservesScoredCandidate(String signal, TradingAgentDirection preference,
                                                            String candidate) {
        agent.setDirectionPreference(preference);
        boolean longSignal = signal.equals("LONG");
        when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", true, true, .5, 0, 50,
                longSignal ? 0 : 60, longSignal ? 60 : 0, false, 0, false, false, false, false, true, signal));
        var result = new DirectionalConfluenceScorer(structures, flows, news, trades, false, true)
                .evaluate(agent, symbol, BigDecimal.valueOf(100), null, "LONG", now);
        assertThat(result.candidate()).isEqualTo(candidate);
        assertThat(result.longSkip()).isEqualTo("SKIP_CHOP_REGIME");
        assertThat(result.shortSkip()).isEqualTo("SKIP_CHOP_REGIME");
        assertThat(result.summary()).contains("模式=区间震荡");
        assertThat(result.rangeReversionMode()).isFalse();
        assertThat(result.confidenceMultiplier()).isEqualTo(1.0);
        assertThat(evaluate("LONG", false).skipReason()).isNull();
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo("SKIP_MID_RANGE");
    }

    @Test void bearishAnchorAndShortSetupOutweighBullishFlowWithoutAnEightyPointFloor() {
        structure(MacroBias.BEAR_BIAS, DirectionSetupType.BREAKOUT_RETEST, "SHORT", 0.5, false, false);
        var bullishFlow = flow(true, OIDirection.LEADING, true, true, true);
        var bearishAnchor = flow(false, OIDirection.LEADING, true, true, true);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(bullishFlow, bearishAnchor));
        var result = evaluate("LONG", false);
        assertThat(result.longSide().anchor()).isZero();
        assertThat(result.longScore()).isEqualTo(40);
        assertThat(result.shortScore()).isEqualTo(75);
        assertThat(result.candidate()).isEqualTo("SHORT");
        assertThat(result.skipReason()).isNull();
        assertThat(result.summary()).contains("模式=趋势跟随", "LONG=40.0 vs SHORT=75.0", "BEAR_BIAS", "BREAKOUT_RETEST", "近2小时无相关新闻");
    }

    @ParameterizedTest
    @CsvSource({
            "0.15,LONG,15,0", "0.18,LONG,15,0", "0.181,SHORT,0,0", "0.28,SHORT,0,0",
            "0.35,SHORT,0,0", "0.50,SHORT,0,0", "0.65,SHORT,0,0", "0.70,SHORT,0,0",
            "0.819,SHORT,0,0", "0.82,SHORT,0,15", "0.85,SHORT,0,15"
    })
    void rangePositionAndRuleTieBreakWorkWithoutASetup(double pos, String expected, int longs, int shorts) {
        structure(MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", pos, true, true);
        var result = evaluate("SHORT", false);
        assertThat(result.longSide().structure()).isEqualTo(longs);
        assertThat(result.shortSide().structure()).isEqualTo(shorts);
        assertThat(result.candidate()).isEqualTo(expected);
        assertThat(result.skipReason()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            // position, EMA deviation, RSI, buy pulse, sell pulse, LONG/SHORT structure, LONG/SHORT CVD
            "0.82,0,62,true,false,0,35,5,0",
            "0.18,0,38,false,true,35,0,0,5",
            "0.78,0,62,true,false,0,0,5,0",
            "0.22,0,38,false,true,0,0,0,5",
            "0.70,0.001,60,true,false,0,0,5,0",
            "0.28,-0.001,40,false,true,0,0,0,5",
            "0.65,0.001,60,true,false,0,0,5,0",
            "0.35,-0.001,40,false,true,0,0,0,5",
            "0.50,0,50,false,false,0,0,0,0"
    })
    void rangeScoresStructureAndObservedCvdByPosition(double position, double dev, double rsi,
            boolean buying, boolean selling, int longStructure, int shortStructure, int longCvd, int shortCvd) {
        boolean sweep = position >= .82 || position <= .18;
        when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, sweep ? DirectionSetupType.SWEEP_RECLAIM : DirectionSetupType.NONE,
                sweep ? (position >= .82 ? "SHORT" : "LONG") : "WAIT", false, false, position, dev, rsi));
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(
                flow(buying, null, null, false, false), flow(selling, null, null, false, false)));
        var result = evaluate(buying ? "LONG" : "SHORT", false);
        assertThat(result.longSide().structure()).isEqualTo(longStructure);
        assertThat(result.shortSide().structure()).isEqualTo(shortStructure);
        assertThat(result.longSide().flow()).isEqualTo(7.5 + longCvd);
        assertThat(result.shortSide().flow()).isEqualTo(7.5 + shortCvd);
        if (longStructure + longCvd != shortStructure + shortCvd) {
            assertThat(result.candidate()).isEqualTo(longStructure + longCvd > shortStructure + shortCvd ? "LONG" : "SHORT");
        }
        assertThat(result.skipReason()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"55,LONG,SHORT", "45,SHORT,LONG", "54.9,LONG,LONG", "45.1,SHORT,SHORT"})
    void rangeTieUsesRsiBeforeRuleDirection(double rsi, String rule, String preferred) {
        when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", true, false, .5, 0, rsi));
        var result = evaluate(rule, false);
        assertThat(result.longScore()).isEqualTo(result.shortScore());
        assertThat(result.candidate()).isEqualTo(preferred);
    }

    @ParameterizedTest
    @CsvSource({"BULL_BIAS,LONG,0.9,0.002,74,LEADING", "BEAR_BIAS,SHORT,0.1,-0.002,26,CAPITULATION"})
    void trendKeepsMomentumAndSetupPointsAtShortTermExtremes(MacroBias bias, String side, double pos,
            double dev, double rsi, OIDirection oi) {
        when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                bias, DirectionSetupType.PULLBACK_CONTINUATION, side, false, false, pos, dev, rsi));
        var aligned = flow(true, oi, true, false, false);
        var opposite = flow(false, oi, true, false, false);
        boolean bullish = "LONG".equals(side);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(
                bullish ? aligned : opposite, bullish ? opposite : aligned));
        var result = evaluate(bullish ? "SHORT" : "LONG", false);
        assertThat(result.candidate()).isEqualTo(side);
        assertThat(result.forSide(side).structure()).isEqualTo(35);
        assertThat(result.forSide(side).flow()).isEqualTo(20);
        assertThat(result.forSide(bullish ? "SHORT" : "LONG").structure()).isZero();
        assertThat(result.forSide(bullish ? "SHORT" : "LONG").flow()).isEqualTo(5);
    }

    @ParameterizedTest
    @CsvSource({"BEAR_BIAS,SHORT,0,85", "BULL_BIAS,LONG,85,0",
            "RANGE_BIAS,SHORT,35,40", "RANGE_BIAS,LONG,40,35"})
    void htfScoresIgnoreFiveMinuteSetupCvdAndAnchor(
            MacroBias bias, String side, int longs, int shorts) {
        boolean bullish = side.equals("LONG");
        var setup = bias == MacroBias.RANGE_BIAS ? DirectionSetupType.SWEEP_RECLAIM
                : DirectionSetupType.PULLBACK_CONTINUATION;
        String opposite = bullish ? "SHORT" : "LONG";
        String setupSide = bias == MacroBias.RANGE_BIAS ? opposite : side;
        when(structures.analyze(symbol, 100, now)).thenReturn(new DirectionalStructureAnalyzer.Result(
                bias, setup, setupSide, false, false, setupSide.equals("LONG") ? .15 : .85, 0, 50, longs, shorts));
        var pulse = flow(true, null, null, true, false);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(
                bullish ? flat : pulse, bullish ? pulse : flat));
        var result = evaluate(opposite, false);
        assertThat(result.longSide().structure()).isEqualTo(longs);
        assertThat(result.shortSide().structure()).isEqualTo(shorts);
        assertThat(result.forSide(opposite).flow()).isEqualTo(7.5);
        assertThat(result.forSide(opposite).anchor()).isZero();
        assertThat(result.candidate()).isEqualTo(side);
    }

    @ParameterizedTest @CsvSource({"LONG,true,false,10", "SHORT,false,true,5",
            "LONG,true,true,15", "SHORT,true,true,15"})
    void fallbackKeepsAnchorWeightsAndDirectionalVeto(String side, boolean btc, boolean relative, int expected) {
        var structure = new DirectionalStructureAnalyzer.Result(MacroBias.RANGE_BIAS,
                DirectionSetupType.NONE, "WAIT", false, false, .5);
        for (boolean veto : List.of(false, true)) {
            var flow = new DirectionalFlowAndAnchorAnalyzer.Result(false, false, null, null, btc, relative,
                    "LONG".equals(side) == veto, "SHORT".equals(side) == veto, 0, 0);
            var score = DirectionalConfluenceScorer.score(side, structure, flow, neutral, false);
            assertThat(score.anchor()).isEqualTo(veto ? 0 : expected);
        }
    }

    @ParameterizedTest @CsvSource({"SHORT_ONLY,SHORT","LONG_ONLY,LONG"})
    void singleSidePreferenceAlwaysSelectsAllowedSide(TradingAgentDirection preference, String expected) {
        agent.setDirectionPreference(preference);
        structure(MacroBias.BEAR_BIAS, DirectionSetupType.PULLBACK_CONTINUATION, "SHORT", 0.1, false, false);
        var assessment = evaluate("LONG", false);
        assertThat(assessment.shortScore()).isGreaterThan(assessment.longScore());
        assertThat(assessment.candidate()).isEqualTo(expected);
        assertThat(assessment.skipReason()).isNull();
    }

    @Test void twoRecentLossesRemoveOnlyThatDirectionsEntireRegimeScore() {
        var loss = new SingleSymbolTradeRecordEntity();
        loss.setRealizedPnlUsdt(BigDecimal.ONE.negate());
        when(trades.strategySettlements(6L, "alice", "PAPER", "LONG", now.minusSeconds(7200), now,
                org.springframework.data.domain.PageRequest.of(0, 2))).thenReturn(List.of(loss, loss), List.of(loss));
        var afterTwo = evaluate("LONG", false);
        assertThat(afterTwo.longSide().regime()).isZero();
        assertThat(afterTwo.shortSide().regime()).isEqualTo(10);
        assertThat(afterTwo.candidate()).isEqualTo("SHORT");
        assertThat(afterTwo.skipReason()).isNull();
        assertThat(evaluate("LONG", false).candidate()).isEqualTo("LONG");
    }

    @Test void perfectConfluenceScoresOneHundred() {
        structure(MacroBias.BULL_BIAS, DirectionSetupType.PULLBACK_CONTINUATION, "LONG", 0.5, false, false);
        var boost = new NewsGateResult("BOOST_LONG", 20, "ETF", false);
        when(news.compare(symbol, now, 0, 0)).thenReturn(new NewsDirectionGuard.Comparison(boost, neutral, null));
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(
                flow(true, OIDirection.LEADING, true, true, false), flat));
        var result = evaluate("SHORT", true);
        assertThat(result.longScore()).isEqualTo(100);
        assertThat(result.skipReason()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"10.0,BEAR_BIAS,true,true", "10.5,BEAR_BIAS,true,false",
            "10.0,RANGE_BIAS,true,false", "10.0,BEAR_BIAS,false,false"})
    void strongOverrideRequiresTwentyPointLeadAndAlignedMacroAndHighImpactNews(
            double longFlow, MacroBias bias, boolean highImpact, boolean confirmed) {
        var adverse = highImpact ? new NewsGateResult("VETO_LONG", 0, "", false) : neutral;
        var bullish = new DirectionalConfluenceScorer.SideScore(adverse, 0, longFlow, 0, 10);
        var bearish = new DirectionalConfluenceScorer.SideScore(new NewsGateResult("BOOST_SHORT", 20, "", false),
                0, 10, 0, 10);
        var structure = new DirectionalStructureAnalyzer.Result(bias, DirectionSetupType.NONE, "WAIT", true, false, 0.5);
        var assessment = new DirectionalConfluenceScorer.Assessment("SHORT", structure, bullish, bearish, null, null);
        assertThat(assessment.stronglyConfirmed()).isEqualTo(confirmed);
    }

    @Test void directionalWarningsOnlyBlockInStrictMode() {
        agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
        structure(MacroBias.BEAR_BIAS, DirectionSetupType.NONE, "WAIT", 0.4, false, false);
        assertGate("SKIP_COUNTER_TREND");
        structure(MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", 0.2, false, true);
        assertGate("SKIP_CHOP_REGIME");
        structure(MacroBias.BULL_BIAS, DirectionSetupType.PULLBACK_CONTINUATION, "LONG", 0.5, false, false);
        var divergent = new DirectionalFlowAndAnchorAnalyzer.Result(false, true, null, null,
                false, false, false, false, 0, 0);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(divergent, flat));
        assertGate("SKIP_FLOW_DIVERGENCE");
        var vetoLong = flow(true, OIDirection.LEADING, true, true, true);
        when(flows.analyzeBoth(symbol, null, now)).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(vetoLong, flat));
        assertGate("SKIP_BTC_ANCHOR");
        var adverse = new NewsGateResult("VETO_LONG", 0, "", false);
        when(news.compare(symbol, now, 0, 0)).thenReturn(new NewsDirectionGuard.Comparison(adverse, neutral, null));
        assertGate("SKIP_NEWS_VETO");
    }

    private void assertGate(String expectedStrictSkip) {
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo(expectedStrictSkip);
        assertThat(evaluate("LONG", false).skipReason()).isNull();
    }

    @Test void strictGatesApplyOnlyWhenOptedIn() {
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo("SKIP_MID_RANGE");
        structure(MacroBias.UNKNOWN, DirectionSetupType.NONE, "WAIT", Double.NaN, false, false);
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo("SKIP_NO_SETUP");
        structure(MacroBias.BULL_BIAS, DirectionSetupType.PULLBACK_CONTINUATION, "LONG", 0.5, false, false);
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo("SKIP_LOW_CONFLUENCE");
        when(news.compare(symbol, now, 0, 0)).thenReturn(new NewsDirectionGuard.Comparison(neutral, neutral, "SKIP_MACRO_WINDOW"));
        assertThat(evaluate("LONG", true).skipReason()).isEqualTo("SKIP_MACRO_WINDOW");
        assertThat(evaluate("LONG", false).skipReason()).isNull();
    }
}

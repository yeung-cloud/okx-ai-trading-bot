package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.crypto.provider.dto.OIDirection;
import com.example.quant.news.NewsDirectionGuard;
import com.example.quant.news.NewsGateResult;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolDirectionEngineIntegrationTest {
    final UserLlmProfileService profiles = mock(UserLlmProfileService.class);
    final AiAnalysisService model = mock(AiAnalysisService.class);
    final DirectionalStructureAnalyzer structures = mock(DirectionalStructureAnalyzer.class);
    final DirectionalFlowAndAnchorAnalyzer flows = mock(DirectionalFlowAndAnchorAnalyzer.class);
    final NewsDirectionGuard news = mock(NewsDirectionGuard.class);
    final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    final DirectionSignalAuditService audit = mock(DirectionSignalAuditService.class);
    final SingleSymbolAiAdvisor advisor = new SingleSymbolAiAdvisor(profiles, model, mock(OkxMarketService.class));
    final LlmRuntimeConfig cfg = new LlmRuntimeConfig("test", "test", "test-model");
    final TradingAgentEntity agent = new TradingAgentEntity();
    final String symbol = "ETH-USDT-SWAP";
    final BigDecimal price = BigDecimal.valueOf(100);
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach void setup() {
        agent.setId(2L);
        agent.setUserName("alice");
        configureScoring(false);
        ReflectionTestUtils.setField(advisor, "directionAudit", audit);
        when(profiles.resolveRuntimeConfig("alice", null)).thenReturn(Optional.of(cfg));
        var neutral = new NewsGateResult("NEUTRAL", 10, "近2小时无相关新闻", false);
        headlines(neutral, neutral);
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", true, false, 0.5));
        // No setup, no news, both below 80. Only BTC and relative weakness favor SHORT.
        var longFlow = new DirectionalFlowAndAnchorAnalyzer.Result(false, false, null, null, false, false, true, false, 0, 0);
        var shortFlow = new DirectionalFlowAndAnchorAnalyzer.Result(false, false, null, null, true, true, true, false, 0, 0);
        when(flows.analyzeBoth(eq(symbol), any(), any())).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(longFlow, shortFlow));
    }

    private void configureScoring(boolean strict) {
        ReflectionTestUtils.setField(advisor, "directionScorer", new DirectionalConfluenceScorer(structures, flows, news, trades, strict));
        ReflectionTestUtils.setField(advisor, "strictGate", strict);
    }

    private void headlines(NewsGateResult bullish, NewsGateResult bearish) {
        when(news.compare(eq(symbol), any(), eq(0d), eq(0d)))
                .thenReturn(new NewsDirectionGuard.Comparison(bullish, bearish, null));
    }

    private void response(String direction, double confidence) {
        var answer = json.createObjectNode().put("direction", direction).put("confidence", confidence)
                .put("tpPrice", 101).put("slPrice", 99.5);
        answer.putObject("exitPlan").put("rPct", "0.5");
        when(model.completeJson(eq(cfg), anyString(), anyString())).thenReturn(answer);
    }

    private DirectionSignalAuditService.Evaluation event() {
        var capture = ArgumentCaptor.forClass(DirectionSignalAuditService.Evaluation.class);
        verify(audit).record(capture.capture());
        return capture.getValue();
    }

    @ParameterizedTest
    @CsvSource({"TRENDING,10,true", "BREAKOUT,20,false"})
    void makerEntryDependsOnRegime(SingleSymbolAiAdvisor.ShortTermRegime regime, int lastVolume, boolean expectedMaker) {
        List<ContractCandle> bars = new ArrayList<>();
        BigDecimal step = new BigDecimal("0.20");
        for (int i = 0; i < 12; i++) {
            BigDecimal close = price.subtract(step.multiply(BigDecimal.valueOf(11 - i)));
            BigDecimal open = close.subtract(step);
            BigDecimal volume = BigDecimal.valueOf(i == 11 ? lastVolume : 10);
            bars.add(new ContractCandle(Instant.EPOCH.plusSeconds(i * 300L), open, close, open, close, volume));
        }
        assertThat(SingleSymbolAiAdvisor.detectShortTermRegime(price, SingleSymbolAiAdvisor.merge5mBars(bars, null)))
                .isEqualTo(regime);
        var candles = mock(DirectionCandles.class);
        when(candles.get(eq(symbol), eq("5m"), any())).thenReturn(bars);
        ReflectionTestUtils.setField(advisor, "directionCandles", candles);
        response("LONG", 90);

        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.preferMaker()).isEqualTo(expectedMaker);

        ReflectionTestUtils.setField(advisor, "preferMakerEntry", false);
        assertThat(advisor.analyze(agent, symbol, price, null, null).preferMaker()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noSetupSkipsTheModelOnlyWhenRequired(boolean requireSetup) {
        if (requireSetup) {
            ReflectionTestUtils.setField(advisor, "requireSetup", true);
        }
        response("LONG", 90);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        var evaluation = event();
        assertThat(evaluation.setupType()).isEqualTo("NONE");
        if (requireSetup) {
            verifyNoInteractions(profiles, model);
            assertThat(plan.direction()).isNull();
            assertThat(plan.skipReason()).isEqualTo("SKIP_NO_SETUP");
            assertThat(evaluation.skipReason()).isEqualTo("SKIP_NO_SETUP");
            assertThat(evaluation.finalDirection()).isNull();
        } else {
            verify(model).completeJson(eq(cfg), anyString(), anyString());
            assertThat(plan.skipReason()).isNull();
            assertThat(plan.direction()).isEqualTo("LONG");
            assertThat(evaluation.finalDirection()).isEqualTo("LONG");
        }
    }

    @ParameterizedTest
    @CsvSource({"NEUTRAL,95,SHORT", "WAIT,79.99,SHORT", "'',0,SHORT", "LONG,5,LONG", "SHORT,1,SHORT"})
    void weakEvidenceAllowsFallbackAndValidModelChoices(String side, double confidence, String expected) {
        response(side, confidence);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo(expected);
        assertThat(plan.skipReason()).isNull();
        assertThat(plan.exitPlan().path("rPct").asText()).isEqualTo("0.5");
        assertThat(plan.reason()).contains("LONG=27.5 vs SHORT=42.5");
        var auditEvent = event();
        assertThat(auditEvent.candidateDirection()).isEqualTo("SHORT");
        assertThat(auditEvent.finalDirection()).isEqualTo(expected);
        assertThat(auditEvent.totalScore()).isEqualTo("SHORT".equals(expected) ? 42.5 : 27.5);
        assertThat(auditEvent.aiConfidence()).isEqualByComparingTo(BigDecimal.valueOf(confidence));
    }

    @ParameterizedTest
    @CsvSource({"LONG,SHORT,35,LONG", "SHORT,LONG,35,SHORT", "SHORT,LONG,34,LONG"})
    void strongHtfGapLocksTheFinalSideWithoutNewsBoost(String candidate, String raw, int gap, String expected) {
        boolean bullish = candidate.equals("LONG");
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                bullish ? MacroBias.BULL_BIAS : MacroBias.BEAR_BIAS, DirectionSetupType.NONE, "WAIT",
                false, false, .5, 0, 50, bullish ? gap : 0, bullish ? 0 : gap));
        response(raw, 99);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo(expected);
        assertThat(plan.signal().rawDirection()).isEqualTo(raw);
        assertThat(plan.tpPrice().compareTo(price)).isEqualTo(expected.equals("LONG") ? 1 : -1);
    }

    @Test void bearishHtfAndMacroNewsOverrideContrarianAiAndKeepShortExitPrices() {
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.BEAR_BIAS, DirectionSetupType.BREAKOUT_RETEST, "SHORT", false, false, 0.3,
                0.0, 50.0, 0, 30));
        var longFlow = new DirectionalFlowAndAnchorAnalyzer.Result(false, false, OIDirection.CAPITULATION, true,
                false, false, true, false, 0, 0);
        var shortFlow = new DirectionalFlowAndAnchorAnalyzer.Result(true, false, OIDirection.CAPITULATION, true,
                true, true, true, false, 0, 0);
        when(flows.analyzeBoth(eq(symbol), any(), any())).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(longFlow, shortFlow));
        headlines(new NewsGateResult("VETO_LONG", 0, "近2小时交易所遭黑客攻击", false),
                new NewsGateResult("BOOST_SHORT", 20, "近2小时交易所遭黑客攻击", false));
        response("LONG", 99);
        var result = advisor.analyze(agent, symbol, price, null, null, new ExitPolicyResolver().resolve(agent, symbol));
        assertThat(result.direction()).isEqualTo("SHORT");
        assertThat(result.signal().rawDirection()).isEqualTo("LONG");
        assertThat(result.reason()).contains("LONG=15.0 vs SHORT=75.0", "大周期与新闻共振");
        assertThat(result.tpPrice()).isLessThan(price);
        assertThat(result.slPrice()).isGreaterThan(price);
        assertThat(result.exitPlan().path("rPct").asText()).isEqualTo("0.5");
        var instructions = ArgumentCaptor.forClass(String.class);
        var digest = ArgumentCaptor.forClass(String.class);
        verify(model).completeJson(eq(cfg), instructions.capture(), digest.capture());
        assertThat(instructions.getValue()).contains("LONG 或 SHORT", "BTC 锚定", "近两小时新闻").doesNotContain("NEUTRAL");
        assertThat(digest.getValue()).contains("BEAR_BIAS", "LONG=15.0 vs SHORT=75.0", "黑客攻击",
                "结构=0/30", "资金流=5.0/15.0", "BTC锚定=0/0");
        assertThat(event().totalScore()).isEqualTo(75);
    }

    @Test void candidateNewsVetoAllowsContrarianAiDespiteLargeGap() {
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.BEAR_BIAS, DirectionSetupType.NONE, "WAIT", false, false, .5, 0, 50, 0, 65));
        headlines(new NewsGateResult("NEUTRAL", 10, "", false), new NewsGateResult("VETO_SHORT", 0, "", false));
        response("LONG", 85);
        assertThat(advisor.analyze(agent, symbol, price, null, null).direction()).isEqualTo("LONG");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void p0GuardStopsCandidateBeforeModelOrContrarianChoiceAfterModel(boolean candidateBlocked) {
        ReflectionTestUtils.setField(advisor, "directionScorer", new DirectionalConfluenceScorer(structures, flows, news, trades, false, true));
        // A veto on the candidate leaves the model free to choose the opposite side at a large gap.
        headlines(new NewsGateResult("VETO_LONG", 0, "", false), new NewsGateResult("NEUTRAL", 10, "", false));
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.BULL_BIAS, DirectionSetupType.NONE, "WAIT", false, false, .5, 0, 50, 70, 0,
                false, candidateBlocked ? 3 : -3, false, false, false, false));
        response("SHORT", 99);
        var result = advisor.analyze(agent, symbol, price, null, null);
        assertThat(result.skipReason()).isEqualTo("SKIP_OVEREXTENDED");
        assertThat(result.direction()).isNull();
        if (candidateBlocked) verifyNoInteractions(model);
        else verify(model).completeJson(eq(cfg), anyString(), anyString());
    }

    @ParameterizedTest @ValueSource(ints = {59, 60})
    void p0RequiresSixtyPointGapBeforeConsultingModel(int gap) {
        ReflectionTestUtils.setField(advisor, "directionScorer",
                new DirectionalConfluenceScorer(structures, flows, news, trades, false, true));
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.BULL_BIAS, DirectionSetupType.NONE, "WAIT", false, false, .5, 0, 50, gap, 0));
        response("LONG", 90);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        if (gap < 60) {
            assertThat(plan.direction()).isNull();
            assertThat(plan.skipReason()).isEqualTo("SKIP_WEAK_GAP");
            verifyNoInteractions(profiles, model);
        } else {
            assertThat(plan.direction()).isEqualTo("LONG");
            assertThat(plan.skipReason()).isNull();
            assertThat(plan.riskMultiplier()).isEqualTo(1.0);
            verify(model).completeJson(eq(cfg), anyString(), anyString());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"LONG", "SHORT", "WAIT"})
    void flatRangeSkipsBeforeModelAndAuditsScoredCandidate(String side) {
        ReflectionTestUtils.setField(advisor, "directionScorer",
                new DirectionalConfluenceScorer(structures, flows, news, trades, false, true));
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", true, true, .5, 0, 50, 0, 0,
                true, 0, false, false, false, false, true, side));
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isNull();
        assertThat(plan.rangeMode()).isFalse();
        assertThat(plan.skipReason()).isEqualTo("SKIP_CHOP_REGIME");
        var evaluation = event();
        assertThat(evaluation.candidateDirection()).isEqualTo("SHORT");
        assertThat(evaluation.finalDirection()).isNull();
        assertThat(evaluation.skipReason()).isEqualTo("SKIP_CHOP_REGIME");
        verifyNoInteractions(profiles, model);
    }

    @Test void reverseModeCannotTurnAnAgreedHighConfidenceLongIntoAShort() {
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        when(structures.analyze(eq(symbol), eq(100d), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.BULL_BIAS, DirectionSetupType.NONE, "WAIT", false, false, .5, 0, 50, 40, 0));
        response("LONG", 90);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.reason()).contains("锁定 LONG");
        assertThat(plan.riskMultiplier()).isEqualTo(.3);
        assertThat(plan.tpPrice()).isGreaterThan(price);
        assertThat(plan.slPrice()).isLessThan(price);
    }

    @Test void reverseFlipsValidAiAndMirrorsExits() {
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        response("SHORT", 17);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.signal().rawDirection()).isEqualTo("SHORT");
        assertThat(plan.slPrice()).isLessThan(price);
        assertThat(plan.tpPrice()).isGreaterThan(price);
        assertThat(event().finalDirection()).isEqualTo("LONG");
    }

    @Test void reverseWithNoValidAiSignalUsesTheAllowedCandidateDirectly() {
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        agent.setDirectionPreference(TradingAgentDirection.SHORT_ONLY);
        response("NEUTRAL", 10);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo("SHORT");
        assertThat(plan.slPrice()).isGreaterThan(price);
        assertThat(plan.tpPrice()).isLessThan(price);
        assertThat(event().finalDirection()).isEqualTo("SHORT");
    }

    @Test void singleSidePreferenceAppliesAfterReversal() {
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        agent.setDirectionPreference(TradingAgentDirection.SHORT_ONLY);
        response("SHORT", 95);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isNull();
        assertThat(plan.skipReason()).isEqualTo("SKIP_DIRECTION_CONFLICT");
        assertThat(event().finalDirection()).isNull();
    }

    @Test void strictModeRecordsCounterfactualAndSkipsBeforeModel() {
        configureScoring(true);
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.skipReason()).isEqualTo("SKIP_MID_RANGE");
        verifyNoInteractions(profiles, model);
        var e = event();
        assertThat(e.candidateDirection()).isEqualTo("SHORT");
        assertThat(e.finalDirection()).isNull();
        assertThat(e.entryRefPrice()).isEqualTo(price);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void paperEngineSizesTheMidrangeShortByScoreAndLossStreakWithoutModels(boolean consecutiveLosses) {
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setActiveSymbol(symbol);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setRunMode(TradingAgentRunMode.PAPER);
        agent.setAllocatedBudgetUsdt(BigDecimal.valueOf(50));
        response("NEUTRAL", 12);
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        var rules = mock(OkxInstrumentRulesProvider.class);
        when(agents.findById(2L)).thenReturn(Optional.of(agent));
        when(runs.save(any())).thenAnswer(call -> call.getArgument(0));
        when(rules.rules(symbol)).thenReturn(new OkxInstrumentRules(symbol, BigDecimal.ONE, "ETH",
                BigDecimal.valueOf(0.01), BigDecimal.valueOf(0.01), BigDecimal.valueOf(0.01), 100));
        var store = new InMemoryMarketStateStore();
        Instant now = Instant.now();
        store.accept(new MarketEvent.TickEvent(symbol, price, price, price, BigDecimal.ONE, now, now));
        var gateway = mock(OkxOrderGateway.class);
        var engine = new SingleSymbolRealtimeTradingEngine(agents, runs, store, gateway, rules, null, null, null,
                null, null, json, new ExitPolicyResolver());
        var loss = new SingleSymbolTradeRecordEntity();
        loss.setRealizedPnlUsdt(BigDecimal.ONE.negate());
        var win = new SingleSymbolTradeRecordEntity();
        win.setRealizedPnlUsdt(BigDecimal.ONE);
        when(trades.strategySettlements(eq(2L), eq("alice"), eq("PAPER"), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), any(Instant.class), eq(org.springframework.data.domain.PageRequest.of(0, 3))))
                .thenReturn(List.of(loss, consecutiveLosses ? loss : win, loss));
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        engine.configureLedger(trades);
        engine.configureProgram(new SingleSymbolProgramDecision(
                new DirectionalConfluenceScorer(structures, flows, news, trades, false), audit,
                true, false, false, true));
        assertThat(engine.processAgent(2L, false).getDecision()).isEqualTo("OPEN_SHORT");
        assertThat(agent.getActivePositionSide()).isEqualTo("short");
        assertThat(event().finalDirection()).isEqualTo("SHORT");
        var trade = ArgumentCaptor.forClass(SingleSymbolTradeRecordEntity.class);
        verify(trades).save(trade.capture());
        assertThat(trade.getValue().getDirection()).isEqualTo("SHORT");
        // 预算与实际保证金分开验证。1% 风险额度按方向分差和连亏缩放，止损含手续费和滑点。
        assertThat(agent.getLastSummary()).contains("预算上限=" + (consecutiveLosses ? "7.50" : "15.00") + " U");
        assertThat(trade.getValue().getContractSize()).isEqualByComparingTo(consecutiveLosses ? "0.04" : "0.08");
        assertThat(trade.getValue().getMarginUsdt()).isEqualByComparingTo(consecutiveLosses ? "0.8" : "1.6");
        assertThat(agent.getActiveMarginUsdt()).isEqualByComparingTo(trade.getValue().getMarginUsdt());
        assertThat(trade.getValue().getInitialStopPrice()).isEqualByComparingTo("101.5");
        assertThat(trade.getValue().getAnalysisReason()).contains("LONG=27.5 vs SHORT=42.5");
        assertThat(trade.getValue().getAiRawDirection()).isNull();
        assertThat(trade.getValue().getAiDirectionMode()).isNull();
        assertThat(trade.getValue().getAiModel()).isNull();
        assertThat(trade.getValue().getSignalSource()).isEqualTo("RULE");
        assertThat(agent.getEntryDirection()).isEqualTo(AgentEntryDirection.REVERSE);
        verifyNoInteractions(gateway, profiles, model);
    }

    @Test void disabledEngineKeepsLegacyModelResponseCompatible() {
        ReflectionTestUtils.setField(advisor, "directionEngineEnabled", false);
        when(model.completeJson(eq(cfg), anyString(), anyString())).thenReturn(json.createObjectNode().put("direction", "SHORT"));
        var plan = advisor.analyze(agent, symbol, price, null, null);
        assertThat(plan.direction()).isEqualTo("SHORT");
        assertThat(plan.rangeMode()).isFalse();
        verifyNoInteractions(flows, audit);
    }
}

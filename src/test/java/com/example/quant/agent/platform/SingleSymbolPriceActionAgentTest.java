package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.news.NewsGateResult;
import com.example.quant.crypto.dto.ContractCandle;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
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

class SingleSymbolPriceActionAgentTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private static final BigDecimal PRICE = BigDecimal.valueOf(100);
    private final UserLlmProfileService profiles = mock(UserLlmProfileService.class);
    private final AiAnalysisService model = mock(AiAnalysisService.class);
    private final OkxMarketService market = mock(OkxMarketService.class);
    private final SingleSymbolAiAdvisor advisor = new SingleSymbolAiAdvisor(profiles, model, market);
    private final DirectionalConfluenceScorer scorer = mock(DirectionalConfluenceScorer.class);
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final LlmRuntimeConfig runtime = new LlmRuntimeConfig("test", "test", "model");
    private final LlmRuntimeConfig backup = new LlmRuntimeConfig("backup-url", "test", "backup");
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach void setup() {
        advisor.setPriceActionMode(true);
        agent.setId(17L);
        agent.setUserName("test");
        ReflectionTestUtils.setField(advisor, "directionScorer", scorer);
        ReflectionTestUtils.setField(advisor, "directionCandles", new DirectionCandles(market));
        when(profiles.resolveRuntimeConfig("test", null)).thenReturn(Optional.of(runtime));
    }

    private void assessment(String longSkip, String shortSkip) {
        int htfScore = "SKIP_WEAK_GAP".equals(longSkip) ? 20 : 65;
        var structure = new DirectionalStructureAnalyzer.Result(MacroBias.BULL_BIAS, DirectionSetupType.NONE,
                "WAIT", false, false, .5, 0, 50, htfScore, 0);
        var bullish = new DirectionalConfluenceScorer.SideScore(new NewsGateResult("BOOST_LONG", 20, "新闻原文", false), htfScore, 0, 0, 0);
        var bearish = new DirectionalConfluenceScorer.SideScore(new NewsGateResult("VETO_SHORT", 0, "新闻原文", false), 0, 0, 0, 0);
        var result = new DirectionalConfluenceScorer.Assessment("LONG", structure, bullish, bearish, longSkip, shortSkip);
        assertThat(result.stronglyConfirmed() && result.locksHtfDirection()).isTrue();
        when(scorer.evaluate(eq(agent), eq(SYMBOL), eq(PRICE), isNull(), anyString(), any())).thenReturn(result);
    }

    private ObjectNode answer(String direction) {
        return json.createObjectNode().put("direction", direction).put("confidence", 76).put("reason", "当前依据")
                .put("marketPhase", "区间整理").put("slPrice", 102.8).put("tpPrice", 94);
    }

    private SingleSymbolAiAdvisor.AiTradePlan analyze() {
        return advisor.analyze(agent, SYMBOL, PRICE, null, null);
    }

    @ParameterizedTest @CsvSource({"SKIP_WEAK_GAP,false", "SKIP_CHOP_REGIME,false", "SKIP_WEAK_GAP,true"})
    void modelCanChooseOppositeDirectionDespitePreAndPostGates(String skip, boolean requireSetup) {
        assessment(skip, "SKIP_COUNTER_4H");
        ReflectionTestUtils.setField(advisor, "requireSetup", requireSetup);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(answer("SHORT"));
        var plan = analyze();
        assertThat(plan.direction()).isEqualTo("SHORT");
        assertThat(plan.skipReason()).isNull();
        verify(model).completeJson(eq(runtime), anyString(), anyString());
        verifyNoInteractions(market);
    }

    @Test void promptUsesClosedCachedPricesAndTheModelCanRejectStrongConsensusWithoutAnyRuleSkip() {
        assessment(null, null);
        var bar = new ContractCandle(Instant.EPOCH, PRICE, BigDecimal.valueOf(108), BigDecimal.valueOf(99),
                BigDecimal.valueOf(106), BigDecimal.TEN);
        var cache = mock(DirectionCandles.class);
        when(cache.cached(eq(SYMBOL), eq("4H"), any())).thenReturn(List.of(bar));
        ReflectionTestUtils.setField(advisor, "directionCandles", cache);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(answer("SHORT"));
        assertThat(analyze().direction()).isEqualTo("SHORT");
        verify(model).completeJson(eq(runtime), anyString(), contains("O/H/L/C=100/108/99/106"));
        verifyNoInteractions(market);
    }

    @Test void promptRequiresDirectionalDecisionAndStructuralExits() {
        assessment(null, null);
        agent.setSystemPrompt("用户定制策略");
        advisor.memoryService = mock(AgentMemoryService.class);
        when(advisor.memoryService.buildMemoryContext(eq(17L), eq("test"), any(Instant.class))).thenReturn("上次成交的复盘");
        var sell = answer("SHORT");
        sell.putObject("exitPlan").put("rPct", 2.8);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(sell);
        var trade = advisor.analyze(agent, SYMBOL, PRICE, null, null, new ExitPolicyResolver().resolve(agent, SYMBOL));
        assertThat(trade.slPrice()).isEqualByComparingTo("102.8");
        assertThat(trade.tpPrice()).isEqualByComparingTo("94");
        assertThat(trade.exitPlan().path("rPct").decimalValue()).isEqualByComparingTo("2.8");
        var system = ArgumentCaptor.forClass(String.class);
        var user = ArgumentCaptor.forClass(String.class);
        verify(model).completeJson(eq(runtime), system.capture(), user.capture());
        assertThat(system.getValue()).contains("必须明确输出 LONG 或 SHORT", "严禁输出 WAIT 或 NEUTRAL",
                        "4H 尚未收复前高", "熊市反抽或诱多，严禁逆势追多抄底，默认顺势选择 SHORT",
                        "4H 尚未跌破前低", "牛市洗盘或诱空，严禁逆势追空摸顶，默认顺势选择 LONG",
                        "只有 1D/4H 明确处于横向箱体、高低点交错无单边方向时", "箱体高空低多、严禁追假突破",
                        "价格位于箱体上半区或临近箱顶阻力带时，禁止因单根 1H/4H 放量阳线追多，默认优先选择 SHORT（除非 4H 已连续站稳箱顶上方且回踩不破）",
                        "价格位于箱体下半区或临近箱底支撑带时，禁止因单根 1H/4H 放量阴线追空，默认优先选择 LONG（除非 4H 已连续跌破箱底下方且反抽不过）",
                        "定格局", "看位置与K线语言", "反方检验", "4H/1H", "1.5%–4.5%", "2.5%–10.0%", "1.5–4.0",
                        "counterRisk", "exitPlan", "生成值 1.5–4.5")
                .doesNotContain("watchPlan", "果断 WAIT", "WAIT 是高质量决策", "五维得分");
        assertThat(user.getValue()).contains("新闻原文", "上次成交的复盘", "用户定制策略")
                .doesNotContain("优选方向", "BOOST_LONG", "VETO_SHORT");
    }

    @ParameterizedTest @ValueSource(strings = {"WAIT", "NEUTRAL", "HOLD", ""})
    void invalidDirectionUsesScoredCandidateDespiteRuleSkip(String invalid) {
        assessment("SKIP_CHOP_REGIME", "SKIP_COUNTER_4H");
        var reply = answer(invalid);
        reply.putObject("exitPlan").put("rPct", 2.8);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(reply);
        var plan = analyze();
        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.skipReason()).isNull();
        assertThat(plan.slPrice()).isEqualByComparingTo("98.5");
        assertThat(plan.exitPlan()).isEqualTo(reply.get("exitPlan"));
    }

    @Test void missingDirectionWithoutAssessmentUsesTheRuleDirection() {
        agent.setDirectionPreference(TradingAgentDirection.SHORT_ONLY);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(json.createObjectNode());
        var plan = analyze();
        assertThat(plan.direction()).isEqualTo("SHORT");
        assertThat(plan.skipReason()).isNull();
        assertThat(plan.slPrice()).isEqualByComparingTo("101.5");
    }

    @Test void respectsUserDirectionPreference() {
        agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(answer("SHORT"), answer("LONG"));
        assertThat(analyze().skipReason()).isEqualTo("SKIP_DIRECTION_CONFLICT");
        assertThat(analyze().direction()).isEqualTo("LONG");
    }

    @ParameterizedTest @CsvSource({"100.8,50,101.5,94", "106,50,104.5,90", "104,99,104,94.4", "100.8,99.9,101.5,97.8",
            "102.8,94,102.8,94"})
    void enforcesBothPriceAndRewardRiskBounds(double sl, double tp, String expectedSl, String expectedTp) {
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenReturn(answer("SHORT").put("slPrice", sl).put("tpPrice", tp));
        var plan = analyze();
        assertThat(plan.slPrice()).isEqualByComparingTo(expectedSl);
        assertThat(plan.tpPrice()).isEqualByComparingTo(expectedTp);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void unconfiguredOrFailedModelRespectsOriginalRuleGate(boolean configured) {
        assessment("SKIP_WEAK_GAP", null);
        if (configured) when(model.completeJson(eq(runtime), anyString(), anyString())).thenThrow(new IllegalStateException());
        else when(profiles.resolveRuntimeConfig("test", null)).thenReturn(Optional.empty());
        var plan = analyze();
        assertThat(plan.skipReason()).isEqualTo("SKIP_WEAK_GAP");
        assertThat(plan.direction()).isNull();
        if (!configured) verifyNoInteractions(model);
    }

    @Test void exhaustedCreditUsesBackupDecisionAndReportsItsModelName() {
        assessment(null, null);
        var unused = new LlmRuntimeConfig("unused", "test", "third");
        when(profiles.resolveRuntimeConfigs("test", null)).thenReturn(List.of(runtime, backup, unused));
        when(model.completeJson(eq(runtime), anyString(), anyString()))
                .thenThrow(new IllegalStateException("AI request failed HTTP 429: credit_balance_exhausted"));
        when(model.completeJson(eq(backup), anyString(), anyString())).thenReturn(answer("SHORT"));

        var plan = analyze();

        assertThat(plan.direction()).isEqualTo("SHORT");
        assertThat(plan.signal().source()).isEqualTo("AI");
        assertThat(plan.modelName()).isEqualTo("backup");
        var calls = inOrder(model);
        var system = ArgumentCaptor.forClass(String.class);
        var user = ArgumentCaptor.forClass(String.class);
        calls.verify(model).completeJson(eq(runtime), system.capture(), user.capture());
        calls.verify(model).completeJson(backup, system.getValue(), user.getValue());
        verifyNoMoreInteractions(model);
        verify(profiles, never()).resolveRuntimeConfig(anyString(), any());
    }

    @Test void exhaustedModelsUseRulePlan() {
        assessment(null, null);
        when(profiles.resolveRuntimeConfigs("test", null)).thenReturn(List.of(runtime, backup));
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenThrow(new IllegalStateException("HTTP 403"));
        when(model.completeJson(eq(backup), anyString(), anyString())).thenThrow(new IllegalStateException("HTTP 503"));

        var plan = analyze();

        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.signal().source()).isEqualTo("RULE");
        assertThat(plan.modelName()).isEqualTo("RULE_FALLBACK");
        var calls = inOrder(model);
        calls.verify(model).completeJson(eq(runtime), anyString(), anyString());
        calls.verify(model).completeJson(eq(backup), anyString(), anyString());
        verifyNoMoreInteractions(model);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void reversalReviewUsesBackupOrKeepsThePositionWhenAllFail(boolean backupAvailable) {
        var bars = java.util.stream.IntStream.range(0, 6).mapToObj(i -> new ContractCandle(
                Instant.ofEpochSecond(i * 300L), PRICE, PRICE, PRICE, PRICE, BigDecimal.ONE)).toList();
        when(market.candles(eq(SYMBOL), eq("5m"), eq(60), any())).thenReturn(bars);
        when(profiles.resolveRuntimeConfigs("test", null)).thenReturn(List.of(runtime, backup));
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenThrow(new IllegalStateException("invalid JSON"));
        var second = when(model.completeJson(eq(backup), anyString(), anyString()));
        if (backupAvailable) second.thenReturn(json.createObjectNode().put("action", "CLOSE").put("reason", "结构破位"));
        else second.thenThrow(new IllegalStateException("timeout"));

        var decision = advisor.reviewOpenPosition(agent, SYMBOL, "long", PRICE, BigDecimal.valueOf(99),
                BigDecimal.valueOf(98), BigDecimal.valueOf(104), -0.5, 20, null, null);

        assertThat(decision.shouldClose()).isEqualTo(backupAvailable);
        assertThat(decision.reason()).isEqualTo(backupAvailable ? "结构破位" : "AI复审异常，保持持仓");
        assertThat(decision.modelName()).isEqualTo(backupAvailable ? "backup" : null);
        verify(model).completeJson(eq(backup), anyString(), anyString());
    }

    @Test void failureWithoutRuleBlockUsesTheRuleSideAndStructuralExitBounds() {
        assessment(null, null);
        when(model.completeJson(eq(runtime), anyString(), anyString())).thenThrow(new IllegalStateException());
        var plan = advisor.analyze(agent, SYMBOL, PRICE, null, BigDecimal.TEN);
        assertThat(plan.direction()).isEqualTo("LONG");
        assertThat(plan.signal().source()).isEqualTo("RULE");
        assertThat(plan.slPrice()).isEqualByComparingTo("95.5");
        assertThat(plan.tpPrice()).isEqualByComparingTo("110");
    }
}

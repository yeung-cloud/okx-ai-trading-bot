package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.news.NewsDirectionGuard;
import com.example.quant.news.NewsGateResult;
import com.example.quant.pit.PointInTimeClock;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:advisor_clock;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class AdvisorClockTest {
    private static final Instant T = Instant.parse("2025-01-01T12:00:00Z");
    private static final String SYMBOL = "BTC-USDT-SWAP";
    @Autowired SingleSymbolTradeRecordRepository trades;
    @Autowired AgentMemoryRepository memories;
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final NewsDirectionGuard news = mock(NewsDirectionGuard.class);
    private final AiAnalysisService model = mock(AiAnalysisService.class);
    private final UserLlmProfileService profiles = mock(UserLlmProfileService.class);

    private SingleSymbolTradeRecordEntity trade(Instant closedAt, int pnl) {
        return trade(closedAt, pnl, closedAt);
    }

    private SingleSymbolTradeRecordEntity trade(Instant closedAt, int pnl, Instant receivedAt) {
        var row = new SingleSymbolTradeRecordEntity();
        row.setAgentId(1L);
        row.setUserName("fixture");
        row.setOrderId("PAPER-" + java.util.UUID.randomUUID());
        row.setSymbol(SYMBOL);
        row.setDirection("LONG");
        row.setStatus("CLOSED");
        row.setEntryPrice(BigDecimal.TEN);
        row.setMarginUsdt(BigDecimal.ONE);
        row.setContractSize(BigDecimal.ONE);
        row.setOpenedAt(T.minusSeconds(3600));
        row.setClosedAt(closedAt);
        if (receivedAt != null) row.recordSettlementReceipt(receivedAt);
        row.setRealizedPnlUsdt(BigDecimal.valueOf(pnl));
        return row;
    }

    @Test void excludeUnknownEqualAndFutureEvenWithinOneHour() {
        var past = trade(T.minusNanos(1), -11);
        var text = SingleSymbolAiAdvisor.buildRecentTradeReview(List.of(trade(null, 555),
                trade(T.plusSeconds(1800), 777), trade(T.plusNanos(1), 888), trade(T, 999), past), T);
        assertThat(text).isEqualTo(SingleSymbolAiAdvisor.buildRecentTradeReview(List.of(past), T))
                .contains("-11.00U");
    }

    private DirectionalConfluenceScorer scorer() {
        agent.setId(1L);
        agent.setUserName("fixture");
        var structures = mock(DirectionalStructureAnalyzer.class);
        var flows = mock(DirectionalFlowAndAnchorAnalyzer.class);
        var flow = new DirectionalFlowAndAnchorAnalyzer.Result(false, false, null, null, false, false, true, false, 0, 0);
        when(flows.analyzeBoth(anyString(), any(), any())).thenReturn(new DirectionalFlowAndAnchorAnalyzer.Both(flow, flow));
        when(structures.analyze(anyString(), anyDouble(), any())).thenReturn(new DirectionalStructureAnalyzer.Result(
                MacroBias.RANGE_BIAS, DirectionSetupType.NONE, "WAIT", true, false, .5));
        var headline = new NewsGateResult("NEUTRAL", 10, "固定摘要", false);
        when(news.compare(anyString(), any(), anyDouble(), anyDouble()))
                .thenReturn(new NewsDirectionGuard.Comparison(headline, headline, null));
        return new DirectionalConfluenceScorer(structures, flows, news, trades, false);
    }

    private SingleSymbolAiAdvisor advisor(PointInTimeClock clock) {
        var config = new LlmRuntimeConfig(null, null, "fixture");
        when(profiles.resolveRuntimeConfigs("fixture", null)).thenReturn(List.of(config));
        when(model.completeJson(eq(config), anyString(), anyString())).thenReturn(new ObjectMapper().createObjectNode()
                .put("direction", "LONG").put("confidence", 90).put("tpPrice", 101).put("slPrice", 99.5));
        var advisor = new SingleSymbolAiAdvisor(profiles, model, null, clock);
        advisor.configureTradeRecordRepository(trades);
        ReflectionTestUtils.setField(advisor, "directionScorer", scorer());
        return advisor;
    }

    private String prompt(SingleSymbolAiAdvisor advisor) {
        clearInvocations(model, news);
        advisor.analyze(agent, SYMBOL, BigDecimal.valueOf(100), null, null);
        verify(news).compare(SYMBOL, T, 0, 0);
        var text = ArgumentCaptor.forClass(String.class);
        verify(model).completeJson(any(), anyString(), text.capture());
        return text.getValue();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void newsAndReviewUseOneClockRead(boolean priceAction) {
        var reads = new AtomicInteger();
        var advisor = advisor(() -> T.plusSeconds(1800L * reads.getAndIncrement()));
        advisor.setPriceActionMode(priceAction);
        trades.save(trade(T.minusSeconds(30), -11));
        trades.save(trade(T.plusSeconds(60), 777));
        assertThat(prompt(advisor)).contains("固定摘要", "-11.00U").doesNotContain("777.00U");
        assertThat(reads.get()).isOne();
    }

    @Test void futureProfitsCannotDisplaceTheSixVisibleTrades() {
        var advisor = advisor(() -> T);
        for (int i = 1; i <= 7; i++) trades.save(trade(T.minusSeconds(i), -i));
        var original = prompt(advisor);
        assertThat(original).contains("近6笔", "-6.00U").doesNotContain("-7.00U");
        for (int i = 0; i < 6; i++) trades.save(trade(T.plusSeconds(1800 + i), 777));
        assertThat(prompt(advisor)).isEqualTo(original);
    }

    @Test void delayedSettlementsCannotDisplaceKnownTradesOrChangeScoresAndMemories() {
        var advisor = advisor(() -> T);
        advisor.memoryService = new AgentMemoryService(memories, null, null, null, null);
        var scorer = scorer();
        for (int i = 1; i <= 6; i++) trades.save(trade(T.minusSeconds(100 + i), -i));
        var before = prompt(advisor);
        var scores = scorer.evaluate(agent, SYMBOL, BigDecimal.TEN, null, "LONG", T);
        for (int i = 1; i <= 6; i++) {
            var row = trades.save(trade(T.minusSeconds(i), 777, i == 1 ? null : T.plusSeconds(i - 2)));
            memory("晚到结算" + i, T.minusSeconds(1), row.getId());
        }
        trades.flush();
        assertThat(prompt(advisor)).isEqualTo(before);
        assertThat(scorer.evaluate(agent, SYMBOL, BigDecimal.TEN, null, "LONG", T)).isEqualTo(scores);
        assertThat(memories.visibleForReview(1L, "fixture", T)).isEmpty();
        assertThat(memories.visibleForReview(1L, "fixture", T.plusSeconds(1))).hasSize(1);
        assertThat(scorer.evaluate(agent, SYMBOL, BigDecimal.TEN, null, "LONG", T.plusSeconds(1))
                .longSide().regime()).isGreaterThan(scores.longSide().regime());
    }

    @Test void streakUsesOnlyTheRequestedOwnerAndVenueBeforePagination() {
        var live = trade(T.minusSeconds(100), 1);
        live.setExchangeMode("LIVE");
        live.setOrderId("live");
        trades.save(live);
        var late = trade(T.minusSeconds(10), -8, T);
        late.setExchangeMode("LIVE");
        late.setOrderId("later");
        trades.save(late);
        var demo = trade(T.minusSeconds(30), -9);
        demo.setExchangeMode("DEMO");
        demo.setOrderId("demo");
        trades.save(demo);
        trades.save(trade(T.minusSeconds(6), -6));
        trades.save(trade(T.minusSeconds(5), -5));
        var page = org.springframework.data.domain.PageRequest.of(0, 2);
        assertThat(trades.strategySettlements(1L, "fixture", "LIVE", null, null, T, page))
                .extracting(SingleSymbolTradeRecordEntity::getOrderId).containsExactly("live");
        assertThat(trades.strategySettlements(1L, "fixture", "DEMO", "LONG", null, T, page))
                .extracting(SingleSymbolTradeRecordEntity::getOrderId).containsExactly("demo");
        assertThat(trades.strategySettlements(1L, "fixture", "PAPER", null, null, T, page))
                .extracting(SingleSymbolTradeRecordEntity::getRealizedPnlUsdt)
                .containsExactly(BigDecimal.valueOf(-5), BigDecimal.valueOf(-6));
        assertThat(trades.strategySettlements(1L, "other", "LIVE", null, null, T, page)).isEmpty();
        // 启动净值按已结算账本汇总。历史展示仍含全部环境。
        var historicalPaper = trade(T.minusSeconds(3), -2);
        historicalPaper.setExchangeMode("LIVE");
        trades.save(historicalPaper);
        var unscoped = trade(T.minusSeconds(1), 888);
        unscoped.setOrderId("unscoped");
        trades.save(unscoped);
        var open = trade(T.minusSeconds(4), 999);
        open.setStatus("OPEN");
        trades.save(open);
        assertThat(trades.settledAgentNet("fixture", 1L, "PAPER")).isEqualByComparingTo("-13");
        assertThat(trades.settledAgentNet("fixture", 1L, "DEMO")).isEqualByComparingTo("-9");
        assertThat(trades.settledAgentNet("fixture", 1L, "LIVE")).isEqualByComparingTo("-7");
        assertThat(trades.settledAgentNet("fixture", 2L, "PAPER")).isZero();
        assertThat(trades.settledAgentNet("other", 1L, "LIVE")).isZero();
        assertThat(trades.settledAgentNet("fixture", 1L, "UNKNOWN")).isZero();
    }

    @Test void recentStopMustAlreadyHaveClosed() {
        var advisor = advisor(() -> T);
        advisor.recordRecentLoss(1L, "LONG", T.minusSeconds(1));
        assertThat(prompt(advisor)).contains("近期风控记忆");
        for (var when : List.of(T, T.plusSeconds(30))) {
            var clean = advisor(() -> T);
            clean.recordRecentLoss(1L, "SHORT", when);
            assertThat(prompt(clean)).doesNotContain("近期风控记忆");
        }
    }

    @Test void sameTimeWinCannotEraseTheTwoKnownLossesFromScoring() {
        var scorer = scorer();
        trades.save(trade(T.minusSeconds(2), -2));
        trades.save(trade(T.minusSeconds(1), -1));
        var baseline = scorer.evaluate(agent, SYMBOL, BigDecimal.TEN, null, "LONG", T);
        assertThat(baseline.longSide().regime()).isZero();
        trades.save(trade(T, 777));
        assertThat(scorer.evaluate(agent, SYMBOL, BigDecimal.TEN, null, "LONG", T)).isEqualTo(baseline);
    }

    @Test void pinnedAndAutomaticMemoriesNeedVisibleVersionsAndClosedTrades() {
        var advisor = advisor(() -> T);
        advisor.memoryService = new AgentMemoryService(memories, null, null, null, null);
        var past = trades.save(trade(T.minusSeconds(90), -2));
        var future = trades.save(trade(T.plusSeconds(30), 777));
        memory("已知记忆", T.minusSeconds(60), past.getId());
        memory("未来平仓记忆", T.minusSeconds(60), future.getId());
        memory("等时置顶", T, null);
        memory("后来置顶", T.plusSeconds(10), null);
        assertThat(prompt(advisor)).contains("已知记忆").doesNotContain("未来平仓记忆", "等时置顶", "后来置顶");
    }

    private void memory(String content, Instant updated, Long tradeId) {
        var row = new AgentMemoryEntity();
        row.setAgentId(1L);
        row.setUserName("fixture");
        row.setSource(tradeId == null ? "MANUAL" : "AUTO_CLOSE_RULE");
        row.setSourceTradeId(tradeId);
        row.setContent(content);
        row.setCreatedAt(T.minusSeconds(60));
        row.setUpdatedAt(updated);
        row.setPinned(true);
        memories.save(row);
    }

    private List<BigDecimal> truncatedReview() {
        // 负对照：重现原有的先取六条、按整小时判定的复盘。
        return trades.findTop6ByAgentIdAndStatusOrderByClosedAtDesc(1L, "CLOSED").stream()
                .filter(row -> Duration.between(row.getClosedAt(), T).toHours() >= 0)
                .map(SingleSymbolTradeRecordEntity::getRealizedPnlUsdt).toList();
    }

    @Test void detectsTruncatedFutureProfit() {
        var advisor = advisor(() -> T);
        trades.save(trade(T.minusSeconds(60), -11));
        var future = trades.save(trade(T.plusSeconds(1800), 123));
        var leaky = truncatedReview();
        var before = prompt(advisor);
        future.setRealizedPnlUsdt(BigDecimal.valueOf(777));
        trades.flush();
        var changed = truncatedReview();
        var error = assertThrows(org.opentest4j.AssertionFailedError.class, () -> assertIterableEquals(leaky, changed));
        assertThat(error.getMessage()).contains("index [0]");
        assertThat(before).contains("-11.00U").doesNotContain("123.00U");
        assertIterableEquals(before.lines().toList(), prompt(advisor).lines().toList());
    }
}

package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.config.AgentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AutoCloseReflectionServiceTest {
    final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    final AgentMemoryService memories = mock(AgentMemoryService.class);
    final UserLlmProfileService profiles = mock(UserLlmProfileService.class);
    final AiAnalysisService ai = mock(AiAnalysisService.class);
    final AgentProperties properties = new AgentProperties();
    final AutoCloseReflectionService service = new AutoCloseReflectionService(trades, memories, profiles, ai, properties);
    final ObjectMapper mapper = new ObjectMapper();
    final AutoCloseReflectionService.Agent agent = new AutoCloseReflectionService.Agent(7L, "alice", 2L, "合约", "fixed");
    final LlmRuntimeConfig config = new LlmRuntimeConfig("http://unused", "test", "test");
    final SingleSymbolTradeRecordEntity trade = new SingleSymbolTradeRecordEntity();

    AutoCloseReflectionServiceTest() {
        trade.setId(8L);
        trade.setAgentId(7L);
        trade.setUserName("alice");
        trade.setSymbol("BTC");
        trade.setDirection("SHORT");
        trade.setStatus("CLOSED");
        trade.setClosedAt(Instant.parse("2026-01-01T10:00:00Z"));
        trade.setOpenedAt(trade.getClosedAt().minusSeconds(600));
        trade.setReferenceEntryPrice(new BigDecimal("100"));
        trade.setEntryPrice(new BigDecimal("100"));
        trade.setRealizedPnlUsdt(BigDecimal.TEN);
        trade.setAnalysisReason("盘口趋势确认");
        when(trades.recentClosedForReflection(eq(7L), eq("alice"), eq("BTC"), anyString(), eq(trade.getClosedAt()), eq(8L), eq(PageRequest.of(0, 10))))
                .thenReturn(List.of(trade));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "LIVE", "PAPER"})
    void automaticResearchCannotAttributeAnUnprovenSettlementToDemo(String storedMode) {
        var binding = new TradingAgentEntity();
        binding.setId(7L);
        binding.setUserName("alice");
        trade.setExchangeMode(storedMode);
        trade.setEntryPrice(BigDecimal.ONE);
        when(trades.findById(8L)).thenReturn(Optional.of(trade));
        try {
            service.submit(binding, trade, "已平仓", "DEMO");
            verify(trades,timeout(3000)).findById(8L);
            verify(trades,after(80).never()).recentClosedForReflection(any(),any(),any(),any(),any(),any(),any());
            verifyNoInteractions(memories, ai, profiles);
        } finally { service.shutdown(); }
    }

    @Test void automaticSettlementUsesOnlyLocalRulesEvenWhenProfilesExist() {
        var binding = mock(TradingAgentEntity.class);
        when(binding.getId()).thenReturn(7L);
        when(binding.getUserName()).thenReturn("alice");
        when(binding.getLlmProfileId()).thenReturn(2L);
        when(trades.findById(8L)).thenReturn(Optional.of(trade));
        when(profiles.resolveRuntimeConfigs("alice", 2L)).thenReturn(List.of(config));
        trade.setExchangeMode("LIVE");
        trade.setEntryPrice(BigDecimal.ONE);
        try {
            service.submit(binding, trade, "已平仓", "LIVE");
            verify(memories,timeout(3000)).recordAutoReflection(eq("alice"),eq(7L),eq(8L),eq("LIVE"),
                    eq("AUTO_CLOSE_RULE"),eq("SYMBOL_NOTE"),eq("BTC"),contains("滑点"));
            verifyNoInteractions(ai, profiles);
            verify(memories,never()).buildMemoryContext(anyLong(), anyString());
        } finally {
            service.shutdown();
        }
    }

    @Test void aiWritesScopedMemoryFromExecutionAndHistory() {
        when(profiles.resolveRuntimeConfig("alice", 2L)).thenReturn(Optional.of(config));
        when(memories.buildMemoryContext(7L, "alice")).thenReturn("置顶纪律");
        when(ai.completeJson(eq(config), anyString(), anyString())).thenReturn(mapper.createObjectNode()
                .put("shouldWrite", true).put("memoryType", "LESSON").put("content", "开仓前复核深度。").put("skipReason", ""));
        service.evaluate(agent, trade, "达到止盈", "LIVE");
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(ai).completeJson(eq(config), anyString(), prompt.capture());
        assertThat(prompt.getValue()).contains("tradeMode=LIVE", "direction=SHORT", "heldSeconds=600",
                "胜率=100.0%", "累计净盈亏USDT=10", "开仓理由=盘口趋势确认", "达到止盈", "置顶纪律");
        verify(memories).recordAutoReflection("alice", 7L, 8L, "LIVE", "AUTO_CLOSE_AI", "LESSON", "BTC", "开仓前复核深度。");
    }

    @Test void invalidReflectionTriesBackupAndHonorsItsSkip() {
        trade.setEntryPrice(new BigDecimal("99.85")); // The rule would write a slippage lesson.
        var backup = new LlmRuntimeConfig("backup", "test", "backup");
        when(profiles.resolveRuntimeConfigs("alice", 2L)).thenReturn(List.of(config, backup));
        when(ai.completeJson(eq(config), anyString(), anyString())).thenReturn(mapper.createObjectNode());
        when(ai.completeJson(eq(backup), anyString(), anyString())).thenReturn(mapper.createObjectNode().put("shouldWrite", false));

        assertThat(service.evaluate(agent, trade, "平仓", "LIVE")).isEmpty();
        verify(ai).completeJson(eq(backup), anyString(), anyString());
        verify(memories, never()).recordAutoReflection(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void aiSkipOrBlankContentDoesNotRunRules(boolean shouldWrite) {
        trade.setEntryPrice(BigDecimal.ONE); // Would always trigger a rule.
        when(profiles.resolveRuntimeConfig("alice", 2L)).thenReturn(Optional.of(config));
        when(ai.completeJson(eq(config), anyString(), anyString())).thenReturn(mapper.createObjectNode()
                .put("shouldWrite", shouldWrite).put("memoryType", "LESSON").put("content", " ").put("skipReason", "重复"));
        assertThat(service.evaluate(agent, trade, "平仓", "LIVE")).isEmpty();
        verify(memories, never()).recordAutoReflection(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"noProfile", "exception", "invalid"})
    void anomalousFillFallsBackToRules(String failure) {
        trade.setEntryPrice(new BigDecimal("99.85")); // Exactly 0.15% adverse for a short.
        if (!failure.equals("noProfile")) {
            when(profiles.resolveRuntimeConfig("alice", 2L)).thenReturn(Optional.of(config));
            var stub = when(ai.completeJson(eq(config), anyString(), anyString()));
            if (failure.equals("exception")) stub.thenThrow(new IllegalStateException());
            else stub.thenReturn(mapper.createObjectNode().put("shouldWrite", "true"));
        }
        service.evaluate(agent, trade, "平仓", "DEMO");
        verify(memories).recordAutoReflection(eq("alice"), eq(7L), eq(8L), eq("DEMO"), eq("AUTO_CLOSE_RULE"),
                eq("SYMBOL_NOTE"), eq("BTC"), contains("滑点"));
    }

    @ParameterizedTest @ValueSource(strings = {"quickLoss", "fundingCost", "streak", "shortfall", "paperNetLoss"})
    void ruleDetectsExecutionProblems(String problem) {
        String mode = "LIVE";
        String expected;
        switch (problem) {
            case "quickLoss" -> {
                trade.setRealizedPnlUsdt(BigDecimal.ONE.negate());
                trade.setOpenedAt(trade.getClosedAt().minusSeconds(300));
                expected = "五分钟";
            }
            case "fundingCost" -> {
                trade.setFeeUsdt(BigDecimal.ONE);
                trade.setFundingFeeUsdt(new BigDecimal("-2.5"));
                expected = "费用";
            }
            case "streak" -> {
                trade.setRealizedPnlUsdt(BigDecimal.ONE.negate());
                var previous = new SingleSymbolTradeRecordEntity();
                previous.setRealizedPnlUsdt(BigDecimal.TEN.negate());
                when(trades.recentClosedForReflection(any(), any(), any(), any(), any(), any(), any())).thenReturn(List.of(trade, previous));
                expected = "连续亏损2笔";
            }
            case "shortfall" -> {
                trade.setTheoreticalNetUsdt(new BigDecimal("20"));
                expected = "低于计划";
            }
            default -> {
                mode = "PAPER";
                trade.setFeeUsdt(new BigDecimal("11"));
                expected = "费用";
            }
        }
        service.evaluate(agent, trade, "平仓", mode);
        verify(memories).recordAutoReflection(eq("alice"), eq(7L), eq(8L), eq(mode), eq("AUTO_CLOSE_RULE"),
                eq("SYMBOL_NOTE"), eq("BTC"), contains(expected));
    }

    @Test void ordinaryFillWithFundingCreditSkipsAndSwitchDisablesEvaluation() {
        trade.setFundingFeeUsdt(new BigDecimal("5"));
        service.evaluate(agent, trade, "平仓", "DEMO");
        verifyNoInteractions(memories, ai);
        properties.autoReflection().setEnabled(false);
        var disabled = new AutoCloseReflectionService(trades, memories, profiles, ai, properties);
        clearInvocations(trades, profiles);
        disabled.evaluate(agent, trade, "平仓", "LIVE");
        disabled.submit(null, null, "", "LIVE");
        verifyNoInteractions(trades, profiles);
    }
}

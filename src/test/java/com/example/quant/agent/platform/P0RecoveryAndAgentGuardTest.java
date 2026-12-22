package com.example.quant.agent.platform;

import com.example.quant.account.ExchangePositionEntity;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.StoredOkxCredential;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.budget.AutoTradeBudgetService;
import com.example.quant.agent.budget.BudgetReservation;
import com.example.quant.agent.lifecycle.AutoTradeLifecycleService;
import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.ContractAnalysisService;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractFactorScore;
import com.example.quant.crypto.dto.ContractKlineAnalysis;
import com.example.quant.crypto.dto.ContractNewsRiskAnalysis;
import com.example.quant.crypto.dto.ContractScoreBreakdown;
import com.example.quant.crypto.dto.ContractSignalType;
import com.example.quant.market.DirectionBias;
import com.example.quant.market.MarketType;
import com.example.quant.risk.RiskLevel;
import com.example.quant.okxtrade.OkxCurrentOrderService;
import com.example.quant.order.OrderConfirmService;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.order.PendingOrderService;
import com.example.quant.system.SystemControlService;
import com.example.quant.task.AutoTradeRecoveryTask;
import com.example.quant.tradeplan.TradePlanService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class P0RecoveryAndAgentGuardTest {

    @Test
    void recoveryStillProtectsOpenPositionWhenAllAgentsArePaused() {
        PendingOrderService pendingOrderService = mock(PendingOrderService.class);
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(new AgentProperties());
        AgentProperties properties = new AgentProperties();
        AutoTradeLifecycleService lifecycleService = mock(AutoTradeLifecycleService.class);
        SystemControlService controlService = mock(SystemControlService.class);
        when(controlService.autoTradeOwnerUsername()).thenReturn("admin");
        when(pendingOrderService.allOrders()).thenReturn(List.of());

        TradingAgentRepository agentRepo = mock(TradingAgentRepository.class);
        when(agentRepo.findByStatusOrderByUpdatedAtAsc(TradingAgentStatus.RUNNING)).thenReturn(List.of());

        ExchangePositionEntity openPos = new ExchangePositionEntity();
        openPos.setUserName("alice");
        openPos.setInstId("ETH-USDT-SWAP");
        openPos.setPosSide("long");
        openPos.setSize(BigDecimal.ONE);
        openPos.setOwnership("MANAGED");
        ExchangePositionRepository posRepo = mock(ExchangePositionRepository.class);
        when(posRepo.findByOwnershipNot("CLOSED")).thenReturn(List.of(openPos));

        PendingOrderRepository orderRepo = mock(PendingOrderRepository.class);
        when(orderRepo.findByStatusIn(anyCollection())).thenReturn(List.of());

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService, budgetService, properties,
                null, lifecycleService, null, null, controlService, null);
        // Inject repositories via reflection or package-visible helper via runScheduled test
        // Use a small subclass/reflection since test is in agent.platform package
        injectField(task, "tradingAgentRepository", agentRepo);
        injectField(task, "exchangePositionRepository", posRepo);
        injectField(task, "pendingOrderRepository", orderRepo);

        java.util.List<String> recoveredUsers = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            recoveredUsers.add(AuthUserContext.currentUsername().orElse("NONE"));
            return null;
        }).when(lifecycleService).runOnce(any(Instant.class));

        task.runScheduled();

        verify(lifecycleService, times(2)).runOnce(any(Instant.class));
        assertTrue(recoveredUsers.contains("admin"));
        assertTrue(recoveredUsers.contains("alice"));
    }

    @Test
    void agentBudgetReservationEnforcesPerAgentAllocation() {
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(new AgentProperties());
        AuthUserContext.runAs("alice", () -> {
            BudgetReservation first = budgetService.reserveAgentBudget(
                    10L, UUID.randomUUID(), UUID.randomUUID(), "BTC-USDT-SWAP",
                    new BigDecimal("60"), new BigDecimal("100"));
            assertTrue(first.reserved());
            assertEquals(0, new BigDecimal("60").compareTo(budgetService.activeAgentBudget(10L)));

            BudgetReservation second = budgetService.reserveAgentBudget(
                    10L, UUID.randomUUID(), UUID.randomUUID(), "ETH-USDT-SWAP",
                    new BigDecimal("50"), new BigDecimal("100"));
            assertFalse(second.reserved());
            assertEquals("AGENT_BUDGET_EXHAUSTED", second.reason());

            // Independent agent 20L still has its own full 100U allocation
            BudgetReservation otherAgent = budgetService.reserveAgentBudget(
                    20L, UUID.randomUUID(), UUID.randomUUID(), "SOL-USDT-SWAP",
                    new BigDecimal("80"), new BigDecimal("100"));
            assertTrue(otherAgent.reserved());
        });
    }

    @Test
    void orchestratorBlocksCrossRoundDuplicateSymbolAndMaxOpenPositions() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        TradingAgentRepository agentRepo = mock(TradingAgentRepository.class);
        AgentRunRepository runRepo = mock(AgentRunRepository.class);
        when(runRepo.save(any(AgentRunEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(agentRepo.save(any(TradingAgentEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        TradingAgentService agentService = mock(TradingAgentService.class);
        UserLlmProfileService llmProfileService = mock(UserLlmProfileService.class);
        AiAnalysisService aiAnalysisService = mock(AiAnalysisService.class);
        OkxCredentialStore credentialStore = mock(OkxCredentialStore.class);
        ContractAnalysisService contractAnalysisService = mock(ContractAnalysisService.class);
        TradePlanService tradePlanService = mock(TradePlanService.class);
        PendingOrderService pendingOrderService = mock(PendingOrderService.class);
        OrderConfirmService orderConfirmService = mock(OrderConfirmService.class);
        PositionSnapshotService positionSnapshotService = mock(PositionSnapshotService.class);
        OkxCurrentOrderService okxCurrentOrderService = mock(OkxCurrentOrderService.class);
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(new AgentProperties());

        when(llmProfileService.resolveRuntimeConfig("alice", 1L))
                .thenReturn(Optional.of(new LlmRuntimeConfig("https://example.com", "key", "test-model")));
        when(aiAnalysisService.completeJson(any(), anyString(), anyString()))
                .thenReturn(mapper.readTree("{\"action\":\"TRADE\",\"instId\":\"BTC-USDT-SWAP\",\"reason\":\"trend\"}"));
        when(credentialStore.findActive("alice"))
                .thenReturn(Optional.of(new StoredOkxCredential("k", "s", "p", "k***")));
        when(okxCurrentOrderService.currentOrders()).thenReturn(List.of());
        when(pendingOrderService.allOrders()).thenReturn(List.of());

        TradingAgentOrchestrator orchestrator = new TradingAgentOrchestrator(
                agentRepo, runRepo, agentService, new AgentProperties(),
                credentialStore, contractAnalysisService, tradePlanService, pendingOrderService, mapper);
        TradingProperties tradingProperties = new TradingProperties(TradingMode.DEMO, false, 120, false);
        orchestrator.configureAutoExecution(orderConfirmService, tradingProperties, null);
        orchestrator.configurePositionAndBudgetGuards(positionSnapshotService, okxCurrentOrderService, budgetService);

        TradingAgentEntity agent = new TradingAgentEntity();
        agent.setId(101L);
        agent.setUserName("alice");
        agent.setName("Trend-1");
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setLlmProfileId(1L);
        agent.setAllocatedBudgetUsdt(new BigDecimal("100"));
        agent.setMaxOpenPositions(2);
        agent.setMinTotalScore(60);
        agent.setMinFinalRankScore(60);
        agent.setDirectionPreference(TradingAgentDirection.BOTH);
        agent.setToolCallingEnabled(false);

        ContractCandidate btc = new ContractCandidate(
                MarketType.OKX_SWAP, "BTC-USDT-SWAP", "BTC", "USDT",
                new BigDecimal("60000"), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.valueOf(100_000_000), BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.valueOf(1_000_000), BigDecimal.ZERO, DirectionBias.BULLISH,
                new BigDecimal("0.01"), 80, new ContractFactorScore(20, 15, 15, 8, 8, 5, 5),
                new BigDecimal("60000"), new BigDecimal("59000"), new BigDecimal("63000"),
                5, new BigDecimal("3.0"), BigDecimal.ONE, BigDecimal.valueOf(50_000),
                BigDecimal.valueOf(50_000), new BigDecimal("2"),
                DirectionBias.BULLISH, DirectionBias.BULLISH, RiskLevel.LOW, List.of(), List.of(), Instant.now(),
                ContractSignalType.STRONG_LONG, "AUTO_TRADE_ALLOWED", "MARKET", BigDecimal.ONE,
                BigDecimal.ONE, new BigDecimal("2"), BigDecimal.valueOf(80),
                new ContractScoreBreakdown(80, 80, 80, 80, 80, 80, 80),
                new ContractKlineAnalysis("UP", "UP", "UP", "BULLISH", "STRENGTHENING",
                        BigDecimal.valueOf(60), BigDecimal.valueOf(30), "TREND", "READY",
                        BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true, Instant.now()),
                ContractNewsRiskAnalysis.low()
        );

        // Case 1: BTC-USDT-SWAP already held on OKX -> cross-round duplicate blocked
        PositionSummary existingBtc = new PositionSummary(
                "BTC-USDT-SWAP", "long", "1", new BigDecimal("59500"),
                BigDecimal.TEN, "OKX_DEMO");
        when(positionSnapshotService.positions()).thenReturn(List.of(existingBtc));

        AgentRunEntity run1 = orchestrator.executeAgentRound(agent, "scan-1", List.of(btc), Map.of(), new HashSet<>());
        assertEquals("BLOCKED", run1.getDecision());
        assertEquals("SYMBOL_ALREADY_HELD_OR_PENDING", agent.getLastErrorCode());
        verify(tradePlanService, never()).createAgentContractPlan(any(), any());

        // Case 2: 2 other positions already open (maxOpenPositions = 2) -> blocked by maxOpenPositions
        PositionSummary pos1 = new PositionSummary("ETH-USDT-SWAP", "long", "1",
                BigDecimal.TEN, BigDecimal.ZERO, "OKX_DEMO");
        PositionSummary pos2 = new PositionSummary("SOL-USDT-SWAP", "long", "1",
                BigDecimal.TEN, BigDecimal.ZERO, "OKX_DEMO");
        when(positionSnapshotService.positions()).thenReturn(List.of(pos1, pos2));

        AgentRunEntity run2 = orchestrator.executeAgentRound(agent, "scan-2", List.of(btc), Map.of(), new HashSet<>());
        assertEquals("BLOCKED", run2.getDecision());
        assertEquals("AGENT_MAX_OPEN_POSITIONS_REACHED", agent.getLastErrorCode());

        when(positionSnapshotService.positions()).thenReturn(List.of());
        assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "no-emergency-control", List.of(btc),
                Map.of(), new HashSet<>()).getDecision());
        assertEquals("PLATFORM_CONTROL_UNAVAILABLE", agent.getLastErrorCode());
        orchestrator.configureAutoExecution(orderConfirmService, tradingProperties, mock(SystemControlService.class));

        for (String size : List.of("", "invalid")) {
            var unknown = new PositionSummary("SOL-USDT-SWAP", "net", size, BigDecimal.ONE, BigDecimal.ZERO, "OKX_DEMO");
            when(positionSnapshotService.positions()).thenReturn(List.of(unknown));
            assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "invalid-position", List.of(btc),
                    Map.of(), new HashSet<>()).getDecision());
            assertEquals("POSITION_OR_ORDER_SNAPSHOT_UNAVAILABLE", agent.getLastErrorCode());
        }
        when(positionSnapshotService.positions()).thenReturn(null);
        assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "no-position-snapshot", List.of(btc),
                Map.of(), new HashSet<>()).getDecision());
        assertEquals("POSITION_OR_ORDER_SNAPSHOT_UNAVAILABLE", agent.getLastErrorCode());
        when(positionSnapshotService.positions()).thenReturn(List.of());
        when(okxCurrentOrderService.currentOrders()).thenReturn(null);
        assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "no-exchange-snapshot", List.of(btc),
                Map.of(), new HashSet<>()).getDecision());
        assertEquals("POSITION_OR_ORDER_SNAPSHOT_UNAVAILABLE", agent.getLastErrorCode());
        when(okxCurrentOrderService.currentOrders()).thenReturn(List.of());
        when(pendingOrderService.allOrders()).thenReturn(null);
        assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "no-local-snapshot", List.of(btc),
                Map.of(), new HashSet<>()).getDecision());
        assertEquals("POSITION_OR_ORDER_SNAPSHOT_UNAVAILABLE", agent.getLastErrorCode());
        when(pendingOrderService.allOrders()).thenReturn(List.of());
        verify(tradePlanService, never()).createAgentContractPlan(any(), any());

        // A timeout after order creation must leave the original reservation for reconciliation.
        when(positionSnapshotService.positions()).thenReturn(List.of());
        var plan = new com.example.quant.tradeplan.TradePlan(UUID.randomUUID(), btc.instId(),
                com.example.quant.tradeplan.TradePlanType.OPEN_LONG, "MARKET", DirectionBias.BULLISH,
                BigDecimal.ONE, btc.entryPrice(), btc.stopLossPrice(), btc.takeProfitPrice(), 5,
                BigDecimal.ONE, BigDecimal.valueOf(50), BigDecimal.ONE, btc.riskRewardRatio(),
                80, BigDecimal.ZERO, BigDecimal.ONE, btc.volume24h(), "isolated", List.of(), List.of(),
                "", false, Instant.now().plusSeconds(120));
        var mismatch = new com.example.quant.tradeplan.TradePlan(UUID.randomUUID(), "ETH-USDT-SWAP",
                plan.action(), plan.orderType(), plan.directionBias(), plan.confidence(), plan.entryPrice(),
                plan.stopLossPrice(), plan.takeProfitPrice(), plan.suggestedLeverage(), plan.suggestedSize(),
                plan.suggestedMargin(), plan.maxLossAmount(), plan.riskRewardRatio(), plan.signalScore(),
                plan.fundingRate(), plan.volatility(), plan.volume24h(), plan.tdMode(), plan.reasonList(),
                plan.riskList(), plan.invalidCondition(), plan.needUserConfirm(), plan.expireTime());
        when(tradePlanService.createAgentContractPlan(any(), any())).thenReturn(mismatch);
        for (var mode : List.of(TradingAgentRunMode.MANUAL_CONFIRM, TradingAgentRunMode.AUTO)) {
            agent.setRunMode(mode);
            assertEquals("BLOCKED", orchestrator.executeAgentRound(agent, "swapped-plan", List.of(btc),
                    Map.of(), new HashSet<>()).getDecision());
            assertEquals("PROGRAM_PLAN_MISMATCH", agent.getLastErrorCode());
        }
        verify(pendingOrderService, never()).createPendingOrder(any(), any());
        verify(pendingOrderService, never()).createAutoPendingOrder(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, AuthUserContext.callAs("alice", () -> budgetService.activeAgentBudget(101L)).signum());
        when(tradePlanService.createAgentContractPlan(any(), any())).thenReturn(plan);
        // A pending manual request is also an actionable order. Re-read the revision after planning.
        agent.setRunMode(TradingAgentRunMode.MANUAL_CONFIRM);
        orchestrator.executeAgentRound(agent,"manual-disabled-before-create",List.of(btc),Map.of(),new HashSet<>());
        verify(pendingOrderService,never()).createPendingOrder(any(),any());
        when(agentRepo.manualExecutionRevision(101L,"alice",TradingAgentStatus.RUNNING)).thenReturn(Optional.of(0L));
        when(positionSnapshotService.verifiedPositions()).thenReturn(List.of(existingBtc),List.of(pos1,pos2),List.of());
        for (String changed : List.of("peer-opened-same-symbol","peer-reached-capacity")) {
            orchestrator.executeAgentRound(agent,changed,List.of(btc),Map.of(),new HashSet<>());
            verify(pendingOrderService,never()).createPendingOrder(any(),any());
        }
        PendingOrderService isolated=new PendingOrderService(120);
        when(pendingOrderService.createPendingOrder(any(),any())).thenAnswer(inv ->
                isolated.createPendingOrder(MarketType.OKX_SWAP,plan));
        assertEquals("MANUAL_ORDER_CREATED",orchestrator.executeAgentRound(agent,"still-authorized",
                List.of(btc),Map.of(),new HashSet<>()).getDecision());
        verify(pendingOrderService,times(1)).createPendingOrder(any(),any());
        agent.setRunMode(TradingAgentRunMode.AUTO);
        var pending = mock(com.example.quant.order.PendingOrder.class);
        when(pending.id()).thenReturn(UUID.randomUUID());
        // Earlier agent in the same owner queue was running while the operator reduced this budget.
        when(agentRepo.executionRevision(101L, "alice", TradingAgentStatus.RUNNING)).thenReturn(Optional.of(1L));
        orchestrator.executeAgentRound(agent, "changed", List.of(btc), Map.of(), new HashSet<>());
        verify(pendingOrderService, never()).createAutoPendingOrder(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, AuthUserContext.callAs("alice", () -> budgetService.activeAgentBudget(101L)).signum());
        when(agentRepo.executionRevision(101L, "alice", TradingAgentStatus.RUNNING)).thenReturn(Optional.of(0L));
        when(pendingOrderService.createAutoPendingOrder(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(pending).thenThrow(new IllegalStateException("creation failed"));
        when(orderConfirmService.confirmAgentAuto(any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    org.junit.jupiter.api.Assertions.assertTrue(AuthUserContext.requiresBoundOkxAccount());
                    AgentEntryGuard.requireUnchanged(agentRepo);
                    throw new IllegalStateException("timeout");
                });
        orchestrator.executeAgentRound(agent, "scan-3", List.of(btc), Map.of(), new HashSet<>());
        verify(orderConfirmService).confirmAgentAuto(any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(llmProfileService, aiAnalysisService);
        assertEquals(0, AuthUserContext.callAs("alice", () -> budgetService.activeAgentBudget(101L))
                .compareTo(new BigDecimal("50")));
        // Only the new reservation can be released when the next creation fails.
        orchestrator.executeAgentRound(agent, "scan-4", List.of(btc), Map.of(), new HashSet<>());
        verify(pendingOrderService, times(2)).createAutoPendingOrder(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, AuthUserContext.callAs("alice", () -> budgetService.activeAgentBudget(101L))
                .compareTo(new BigDecimal("50")));
    }

    private static void injectField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }
}

package com.example.quant.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.quant.account.ClosePositionRecoveryService;
import com.example.quant.agent.budget.AutoTradeBudgetService;
import com.example.quant.agent.budget.BudgetAllocation;
import com.example.quant.agent.budget.BudgetAllocationRequest;
import com.example.quant.agent.budget.BudgetReservation;
import com.example.quant.agent.budget.BudgetReservationStatus;
import com.example.quant.agent.lifecycle.AutoTradeLifecycleService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingProperties;
import com.example.quant.market.DirectionBias;
import com.example.quant.market.MarketType;
import com.example.quant.order.OrderExecutionResult;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderService;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxCurrentOrderSyncService;
import com.example.quant.okxtrade.OkxTradeAdapter;
import com.example.quant.tradeplan.TradePlan;
import com.example.quant.tradeplan.TradePlanType;
import com.example.quant.system.SystemControlService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AutoTradeRecoveryTaskTest {

    @Test
    void pendingManualCloseSchedulesItsOwnerEvenWithNoRunningAgentOrPosition() {
        var recovery = org.mockito.Mockito.mock(ClosePositionRecoveryService.class);
        org.mockito.Mockito.when(recovery.ownersWithUnresolvedCloses()).thenReturn(List.of("manual-owner"));
        var settings = new AgentProperties();
        var task = new AutoTradeRecoveryTask(new PendingOrderService(120),
                new ContextCapturingBudgetService(settings), settings, null, null, recovery, null, null);
        org.mockito.Mockito.when(recovery.runOnce(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            assertThat(AuthUserContext.currentUsername()).contains("manual-owner");
            return new ClosePositionRecoveryService.CloseRecoveryResult(0);
        });
        task.recoverActiveAgentOwners();
        org.mockito.Mockito.verify(recovery).runOnce(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void scheduledRecoveryRunsAsAutoTradeOwnerForBudgetAndOkxContext() {
        AgentProperties properties = new AgentProperties();
        ContextCapturingBudgetService budgetService = new ContextCapturingBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        SystemControlService systemControlService = new SystemControlService(tradingProperties());
        AuthUserContext.callAs("userA", () -> systemControlService.enableAutoTrade(new BigDecimal("50")));
        BudgetAllocation allocation = AuthUserContext.callAs("userA", () -> budgetService.allocate(request()));
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation ownerReservation = AuthUserContext.callAs("userA", () -> budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        ));
        BudgetReservation localAdminReservation = budgetService.reserveBudget(
                samplePlan().id(),
                UUID.randomUUID(),
                "LOCAL-USDT-SWAP",
                new BigDecimal("1"),
                new BigDecimal("50")
        );
        PendingOrder order = AuthUserContext.callAs("userA", () -> pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                ownerReservation.reservationId(),
                allocation,
                "AUTOownerctx"
        ));
        order.markUnknownSubmitStatus("OKX submit timeout");
        ContextCapturingOkxTradeAdapter okxTradeAdapter = new ContextCapturingOkxTradeAdapter();
        ContextCapturingLifecycle lifecycleService = new ContextCapturingLifecycle();
        ContextCapturingCloseRecovery closeRecovery = new ContextCapturingCloseRecovery();
        ContextCapturingCurrentOrderSync syncService = new ContextCapturingCurrentOrderSync();
        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                okxTradeAdapter,
                lifecycleService,
                closeRecovery,
                syncService,
                systemControlService
        );

        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.recoveredUnknownSubmits()).isEqualTo(1);
        assertThat(okxTradeAdapter.username).isEqualTo("userA");
        assertThat(syncService.username).isEqualTo("userA");
        assertThat(lifecycleService.username).isEqualTo("userA");
        assertThat(closeRecovery.username).isEqualTo("userA");
        assertThat(budgetService.markUsedUsername).isEqualTo("userA");
        assertThat(budgetService.reservation(ownerReservation.reservationId())).isEmpty();
        assertThat(AuthUserContext.callAs("userA", () -> budgetService.reservation(ownerReservation.reservationId()))
                .orElseThrow().status())
                .isEqualTo(BudgetReservationStatus.USED);
        assertThat(budgetService.reservation(localAdminReservation.reservationId()).orElseThrow().status())
                .isEqualTo(BudgetReservationStatus.RESERVED);
    }

    @Test
    void skipsRecoveryWhenOwnerIsMissing() {
        AgentProperties properties = new AgentProperties();
        ContextCapturingBudgetService budgetService = new ContextCapturingBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        MissingOwnerSystemControlService systemControlService = new MissingOwnerSystemControlService();
        ContextCapturingCurrentOrderSync syncService = new ContextCapturingCurrentOrderSync();
        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                null,
                null,
                null,
                syncService,
                systemControlService
        );

        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.attentionRequired()).isEqualTo(1);
        assertThat(syncService.calls).isZero();
    }

    @Test
    void recoversUnknownSubmitStatusByClientOrderIdWhenOkxOrderExistsButNotFilled() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        );
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                reservation.reservationId(),
                allocation,
                "AUTOunknownexists"
        );
        order.setExecutableContractQuantity(new BigDecimal("0.33"));
        order.markUnknownSubmitStatus("OKX submit timeout");

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                new OkxTradeAdapter(new QueryExistingOrderGateway())
        );
        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.recoveredUnknownSubmits()).isEqualTo(1);
        assertThat(order.status()).isEqualTo(OrderStatus.SUBMITTED);
        assertThat(order.externalOrderId()).isEqualTo("recovered-ord-1");
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RESERVED);
    }

    @Test
    void marksUnknownSubmitBudgetUsedOnlyWhenRecoveredOrderIsFilled() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        );
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                reservation.reservationId(),
                allocation,
                "AUTOunknownfilled"
        );
        order.setExecutableContractQuantity(new BigDecimal("0.45"));
        order.markUnknownSubmitStatus("OKX submit timeout");

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                new OkxTradeAdapter(new QueryExistingOrderGateway("filled", "0.45"))
        );
        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.recoveredUnknownSubmits()).isEqualTo(1);
        assertThat(order.status()).isEqualTo(OrderStatus.SUBMITTED);
        assertThat(order.externalOrderId()).isEqualTo("recovered-ord-1");
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.USED);
    }

    @Test
    void unresolvedSubmitNeverReleasesBudgetOrAllowsAutomaticRetry() {
        AgentProperties properties = new AgentProperties();
        properties.recovery().setUnknownSubmitStatusTimeoutSeconds(0);
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        );
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                reservation.reservationId(),
                allocation,
                "AUTOunknownmissing"
        );
        order.markUnknownSubmitStatus("OKX submit timeout");

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                new OkxTradeAdapter(new QueryMissingOrderGateway())
        );
        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.releasedReservations()).isZero();
        assertThat(result.attentionRequired()).isEqualTo(1);
        assertThat(order.status()).isEqualTo(OrderStatus.UNKNOWN_SUBMIT_STATUS);
        assertThat(order.rejectReason()).contains("OKX_CLORDID_NOT_FOUND_AFTER_TIMEOUT");
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RESERVED);
    }

    @Test
    void restartWindowSubmittingStateIsReconciledByStableClientOrderId() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(), pendingOrderId, "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(), new BigDecimal("50"));
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP, samplePlan(), pendingOrderId,
                allocation.finalOrderMarginUsdt(), reservation.reservationId(), allocation,
                "AUTOrestartwindow");
        order.setExecutableContractQuantity(new BigDecimal("0.33"));
        order.transition(OrderStatus.BUDGET_RESERVED, OrderStatus.SUBMITTING);

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                new OkxTradeAdapter(new QueryExistingOrderGateway())
        );

        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.recoveredUnknownSubmits()).isEqualTo(1);
        assertThat(order.status()).isEqualTo(OrderStatus.SUBMITTED);
        assertThat(order.externalOrderId()).isEqualTo("recovered-ord-1");
    }

    @Test
    void restartDuringConfirmingRollsBackToReservedBeforeAnyExchangeSubmit() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(), pendingOrderId, "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(), new BigDecimal("50"));
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP, samplePlan(), pendingOrderId,
                allocation.finalOrderMarginUsdt(), reservation.reservationId(), allocation,
                "AUTOconfirmrestart");
        order.transition(OrderStatus.BUDGET_RESERVED, OrderStatus.CONFIRMING);

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService, budgetService, properties);

        task.runOnce();

        assertThat(order.status()).isEqualTo(OrderStatus.BUDGET_RESERVED);
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get().extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RESERVED);

        order.transition(OrderStatus.BUDGET_RESERVED, OrderStatus.CONFIRMING);
        order.transition(OrderStatus.CONFIRMING, OrderStatus.CONFIRMED);
        task.runOnce();
        assertThat(order.status()).isEqualTo(OrderStatus.BUDGET_RESERVED);
    }

    @Test
    void unconfirmedReleaseDoesNotClaimSuccessOrPreventPositionProtection() {
        var properties = new AgentProperties();
        var budget = new AutoTradeBudgetService(properties) {
            @Override public BudgetReservation release(UUID id, String reason) {
                return reservation(id).orElseThrow();
            }
        };
        var pending = new PendingOrderService(120);
        for (boolean closed : List.of(false, true)) {
            var plan = samplePlan();
            UUID id = UUID.randomUUID();
            var held = budget.reserveBudget(plan.id(), id, plan.instId(), BigDecimal.ONE, BigDecimal.TEN);
            var order = pending.createAutoPendingOrder(MarketType.OKX_SWAP, plan, id, BigDecimal.ONE,
                    held.reservationId(), null, "fixture" + closed);
            if (closed) {
                budget.markUsed(held.reservationId());
                order.markClosed("POSITION_CLOSED");
            } else {
                order.markRejected("OKX_REJECTED");
            }
        }
        var lifecycle = new ContextCapturingLifecycle();
        var events = org.mockito.Mockito.mock(com.example.quant.agent.event.TradeEventService.class);
        var task = new AutoTradeRecoveryTask(pending, budget, properties, null, lifecycle, null, null, null, events);
        assertThat(task.runOnce().releasedReservations()).isZero();
        assertThat(lifecycle.username).isNotNull();
        assertThat(budget.usedBudget()).isEqualByComparingTo("1");
        assertThat(budget.reservedBudget()).isEqualByComparingTo("1");
        org.mockito.Mockito.verify(events, org.mockito.Mockito.times(2)).record(org.mockito.ArgumentMatchers.argThat(
                event -> "BUDGET_RELEASE_UNCONFIRMED".equals(event.reasonCode())));
        org.mockito.Mockito.verify(events, org.mockito.Mockito.never()).record(org.mockito.ArgumentMatchers.argThat(
                event -> event.eventType() == com.example.quant.agent.event.TradeEventType.BUDGET_RELEASED));
    }

    @Test
    void releasesReservedBudgetForFailedPendingOrder() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "BTC-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        );
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                reservation.reservationId(),
                allocation,
                "AUTO_plan_pending_test"
        );
        order.markRejected("OKX拒绝");

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(pendingOrderService, budgetService, properties);
        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.releasedReservations()).isEqualTo(1);
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RELEASED);
    }

    @Test
    void marksExpiredReservedPendingOrderAndReleasesBudget() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        Instant createdAt = Instant.parse("2020-01-01T00:00:00Z");
        PendingOrderService pendingOrderService = new PendingOrderService(
                1,
                Clock.fixed(createdAt, ZoneOffset.UTC)
        );
        BudgetAllocation allocation = budgetService.allocate(request());
        UUID pendingOrderId = UUID.randomUUID();
        BudgetReservation reservation = budgetService.reserveBudget(
                samplePlan().id(),
                pendingOrderId,
                "ETH-USDT-SWAP",
                allocation.finalOrderMarginUsdt(),
                new BigDecimal("50")
        );
        PendingOrder order = pendingOrderService.createAutoPendingOrder(
                MarketType.OKX_SWAP,
                samplePlan(),
                pendingOrderId,
                allocation.finalOrderMarginUsdt(),
                reservation.reservationId(),
                allocation,
                "AUTO_plan_pending_expired"
        );

        assertThat(order.status()).isEqualTo(OrderStatus.BUDGET_RESERVED);
        assertThat(order.isExpired(Instant.parse("2020-01-01T00:00:02Z"))).isTrue();
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RESERVED);

        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(pendingOrderService, budgetService, properties);
        AutoTradeRecoveryTask.RecoveryResult result = task.runOnce();

        assertThat(result.expiredOrders()).isEqualTo(1);
        assertThat(order.status()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(budgetService.reservation(reservation.reservationId()))
                .get()
                .extracting(BudgetReservation::status)
                .isEqualTo(BudgetReservationStatus.RELEASED);
    }

    @Test
    void invokesClosePositionRecoveryDuringScheduledRecovery() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        CountingCloseRecovery closeRecovery = new CountingCloseRecovery();
        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                null,
                null,
                closeRecovery
        );

        task.runOnce();

        assertThat(closeRecovery.calls).isEqualTo(1);
    }

    @Test
    void invokesCurrentOrderSyncDuringScheduledRecovery() {
        AgentProperties properties = new AgentProperties();
        AutoTradeBudgetService budgetService = new AutoTradeBudgetService(properties);
        PendingOrderService pendingOrderService = new PendingOrderService(120);
        CountingCurrentOrderSync syncService = new CountingCurrentOrderSync();
        AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
                pendingOrderService,
                budgetService,
                properties,
                null,
                null,
                null,
                syncService
        );

        task.runOnce();

        assertThat(syncService.calls).isEqualTo(1);
    }

    private static BudgetAllocationRequest request() {
        return new BudgetAllocationRequest(
                new BigDecimal("50"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                1,
                new BigDecimal("92"),
                new BigDecimal("30"),
                new BigDecimal("2"),
                "LOW",
                "BULLISH",
                BigDecimal.ZERO,
                new BigDecimal("2.2")
        );
    }

    private static TradePlan samplePlan() {
        return new TradePlan(
                UUID.randomUUID(),
                "BTC-USDT-SWAP",
                TradePlanType.OPEN_LONG,
                "MARKET",
                DirectionBias.BULLISH,
                new BigDecimal("0.9"),
                new BigDecimal("100"),
                new BigDecimal("98"),
                new BigDecimal("104"),
                2,
                BigDecimal.ONE,
                new BigDecimal("22.5"),
                new BigDecimal("100"),
                new BigDecimal("2"),
                90,
                BigDecimal.ZERO,
                BigDecimal.ONE,
                new BigDecimal("100000000"),
                "cross",
                List.of("test"),
                List.of(),
                "",
                true,
                Instant.now().plusSeconds(120)
        );
    }

    private static TradingProperties tradingProperties() {
        return new TradingProperties("SEMI_AUTO", true, true, 120, false);
    }

    private static String currentUsername() {
        return AuthUserContext.currentUsername().orElse("local-admin");
    }

    private static class MissingOwnerSystemControlService extends SystemControlService {
        MissingOwnerSystemControlService() {
            super(tradingProperties());
        }

        @Override
        public String autoTradeOwnerUsername() {
            return "";
        }
    }

    private static class ContextCapturingBudgetService extends AutoTradeBudgetService {
        private String markUsedUsername;

        ContextCapturingBudgetService(AgentProperties agentProperties) {
            super(agentProperties);
        }

        @Override
        public synchronized BudgetReservation markUsed(UUID reservationId) {
            markUsedUsername = currentUsername();
            return super.markUsed(reservationId);
        }
    }

    private static class ContextCapturingOkxTradeAdapter extends OkxTradeAdapter {
        private String username;

        ContextCapturingOkxTradeAdapter() {
            super(new QueryExistingOrderGateway());
        }

        @Override
        public OrderExecutionResult recoverUnknownSubmitStatus(PendingOrder order) {
            username = currentUsername();
            return OrderExecutionResult.filled("owner-okx-order", "recovered filled order");
        }
    }

    private static class ContextCapturingLifecycle extends AutoTradeLifecycleService {
        private String username;

        ContextCapturingLifecycle() {
            super(null, null, new AgentProperties(), null, null);
        }

        @Override
        public LifecycleRunResult runOnce(Instant now) {
            username = currentUsername();
            return new LifecycleRunResult(0, 0, 0, 0, 0, 0);
        }
    }

    private static class ContextCapturingCloseRecovery extends ClosePositionRecoveryService {
        private String username;

        ContextCapturingCloseRecovery() {
            super(null, null, null, null, null);
        }

        @Override
        public CloseRecoveryResult runOnce(Instant now) {
            username = currentUsername();
            return new CloseRecoveryResult(0);
        }
    }

    private static class QueryExistingOrderGateway implements OkxOrderGateway {
        private final String state;
        private final String accFillSz;

        QueryExistingOrderGateway() {
            this("live", "0");
        }

        QueryExistingOrderGateway(String state, String accFillSz) {
            this.state = state;
            this.accFillSz = accFillSz;
        }

        @Override
        public JsonNode placeOrder(Map<String, Object> payload) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public JsonNode queryOrder(Map<String, String> payload) {
            ObjectNode root = new ObjectMapper().createObjectNode();
            ObjectNode item = root.putArray("data").addObject();
            item.put("ordId", "recovered-ord-1");
            item.put("clOrdId", payload.get("clOrdId"));
            item.put("state", state);
            item.put("accFillSz", accFillSz).put("instId", payload.get("instId")).put("side","buy")
                    .put("posSide","long").put("tdMode","cross").put("ordType","market")
                    .put("sz","filled".equals(state) ? "0.45" : "0.33").put("reduceOnly",false);
            return root.put("code","0");
        }
    }

    private static class QueryMissingOrderGateway implements OkxOrderGateway {
        @Override
        public JsonNode placeOrder(Map<String, Object> payload) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public JsonNode queryOrder(Map<String, String> payload) {
            return new ObjectMapper().createObjectNode().putArray("data");
        }
    }

    private static class CountingCloseRecovery extends ClosePositionRecoveryService {
        private int calls;

        CountingCloseRecovery() {
            super(null, null, null, null, null);
        }

        @Override
        public CloseRecoveryResult runOnce(Instant now) {
            calls++;
            return new CloseRecoveryResult(0);
        }
    }

    private static class CountingCurrentOrderSync extends OkxCurrentOrderSyncService {
        protected int calls;

        CountingCurrentOrderSync() {
            super(null, null);
        }

        @Override
        public SyncResult syncOnce() {
            calls++;
            return new SyncResult(0, 0, 0, false, null, List.of());
        }
    }

    private static class ContextCapturingCurrentOrderSync extends CountingCurrentOrderSync {
        private String username;

        @Override
        public SyncResult syncOnce() {
            username = currentUsername();
            return super.syncOnce();
        }
    }
}

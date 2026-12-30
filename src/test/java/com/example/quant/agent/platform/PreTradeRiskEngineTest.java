package com.example.quant.agent.platform;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AccountRiskProperties;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderEntity;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.tradeplan.CanonicalExecutablePlan;
import com.example.quant.tradeplan.TradePlanType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PreTradeRiskEngineTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private final AccountSnapshotService accounts = mock(AccountSnapshotService.class);
    private final PendingOrderRepository orders = mock(PendingOrderRepository.class);
    private final TradingAgentRepository agents = mock(TradingAgentRepository.class);
    private final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    private final LedgerPnlService ledger = mock(LedgerPnlService.class);
    private final AccountRiskProperties caps = new AccountRiskProperties();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Object> payload = new HashMap<>();
    private PreTradeRiskEngine risk;
    private final PositionSnapshotService positions = mock(PositionSnapshotService.class);
    private final AccountDayRisk dayRisk = mock(AccountDayRisk.class);

    private PreTradeRiskEngine engine(AccountSnapshotService live, OkxInstrumentRulesProvider instruments) {
        var limits = new ContractProperties(true, "OKX", 30, "SWAP", "USDT", null, null,
                null, null, 10, "isolated", null, new BigDecimal("0.01"), new BigDecimal("0.03"), null, false);
        var properties = new SingleSymbolProperties();
        properties.setEnabled(true);
        return new PreTradeRiskEngine(new AccountRiskGuardService(caps,null,null),live,positions,ledger,dayRisk,
                orders, agents, trades, instruments, properties, limits, new AgentProperties(), mapper);
    }

    private OkxInstrumentRules rules(String symbol) {
        return new OkxInstrumentRules(symbol,new BigDecimal("0.01"),"BTC",
                BigDecimal.ONE,BigDecimal.ONE,new BigDecimal("0.1"));
    }

    private static AccountSnapshotService.VerifiedFunds funds(String equity) {
        var available = new BigDecimal("1000");
        return new AccountSnapshotService.VerifiedFunds(new BigDecimal(equity), available, available);
    }

    @BeforeEach
    void setup() {
        when(accounts.verifiedFunds()).thenReturn(funds("1000"));
        when(positions.verifiedRiskPositions()).thenReturn(List.of());
        when(ledger.summary("alice")).thenReturn(new LedgerPnlService.Summary(null, null, null, null,
                BigDecimal.ZERO, "EXCHANGE_RECENT_LEDGER"));
        daily("0", "0");
        risk = engine(accounts,this::rules);
        payload.putAll(Map.of("clOrdId", "entry1", "instId", SYMBOL, "side", "buy", "tdMode", "isolated",
                "ordType", "market", "sz", "1", "attachAlgoOrds", List.of(Map.of(
                        "slTriggerPx", "79200", "slTriggerPxType", "mark", "slOrdPx", "-1"))));
    }

    @Test void ordinaryFinalBalanceMustStillCoverTheOpeningFeeOfTheApprovedPlan() throws Exception {
        var order = ordinary("buy","81000","81");
        var codec = new ObjectMapper().findAndRegisterModules();
        com.fasterxml.jackson.databind.node.ObjectNode stored = codec.valueToTree(order.canonicalExecutablePlan());
        var riskNode = (com.fasterxml.jackson.databind.node.ObjectNode) stored.path("risk");
        riskNode.put("requiredAvailableUsdt", new BigDecimal("81.405"));
        var decoded = codec.treeToValue(stored, CanonicalExecutablePlan.class);
        when(order.canonicalExecutablePlan()).thenReturn(decoded);
        var client = mock(OkxRestClient.class);
        risk = engine(new AccountSnapshotService(client),this::rules);
        when(client.privateGet("/api/v5/account/balance"))
                .thenReturn(balance("81.404999","100"),balance("81.405","100"),balance("81","100"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        verifyEntry();
        riskNode.remove("requiredAvailableUsdt");
        var old = codec.treeToValue(stored, CanonicalExecutablePlan.class);
        when(order.canonicalExecutablePlan()).thenReturn(old);
        verifyEntry();
    }

    @Test
    void queuedAgentMustRemainEligibleAtEveryLeverageOrSendRecheck() {
        var agent = new TradingAgentEntity();
        agent.setId(7L);
        agent.setUserName("alice");
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setRevision(14);
        when(agents.executionRevision(7L,"alice", TradingAgentStatus.RUNNING))
                .thenReturn(java.util.Optional.of(14L), java.util.Optional.empty());
        var approval = AgentEntryGuard.capture(agent, false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> approval.execute(agents, () -> {
            risk.requireEntriesEnabled();
            return true;
        })).hasMessage("AGENT_AUTHORIZATION_CHANGED");
        org.assertj.core.api.Assertions.assertThat(AuthUserContext.requiresBoundOkxAccount()).isFalse();
        // A stale revision must be denied even with a matching running state.
        when(agents.executionRevision(7L,"alice", TradingAgentStatus.RUNNING)).thenReturn(java.util.Optional.of(15L));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> approval.execute(agents, () -> true))
                .hasMessage("AGENT_AUTHORIZATION_CHANGED");
        agent.setStatus(TradingAgentStatus.PAUSED);
        when(agents.executionRevision(7L,"alice", TradingAgentStatus.PAUSED)).thenReturn(java.util.Optional.of(14L));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                AgentEntryGuard.capture(agent, false).execute(agents, () -> true)).hasMessage("AGENT_AUTHORIZATION_CHANGED");
        org.assertj.core.api.Assertions.assertThat(AgentEntryGuard.capture(agent, true)
                .execute(agents, AuthUserContext::requiresBoundOkxAccount)).isTrue();
        risk.requireEntriesEnabled(); // scope is restored for the next action on this worker.
    }

    private void verifyEntry() {
        AuthUserContext.runAs("alice", () -> risk.verify(payload, TradingMode.DEMO));
    }

    private TradingAgentEntity fixed(long timestamp) throws Exception {
        var agent = new TradingAgentEntity();
        agent.setId(1L);
        agent.setUserName("alice");
        agent.setActiveSymbol(SYMBOL);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setAllocatedBudgetUsdt(new BigDecimal("1000"));
        var policy = new ExitPolicyResolver().resolve(agent, SYMBOL);
        var intent = new SingleSymbolLiveEntry.Intent("entry1", SYMBOL, "long", 10, BigDecimal.ONE,
                new BigDecimal("80000"), new BigDecimal("82000"), new BigDecimal("79200"), "model", "reason",
                null, policy.toJson(), "DEMO", timestamp, timestamp, null);
        agent.setPendingEntryJson(mapper.writeValueAsString(intent));
        when(agents.findByUserNameOrderByUpdatedAtDesc("alice")).thenReturn(List.of(agent));
        return agent;
    }

    @Test
    void incompleteFillArrivingAfterApprovalBlocksTheActualSendWithoutChangingOtherOwners() throws Exception {
        fixed(System.currentTimeMillis());
        var approval = AuthUserContext.callAs("alice", () -> risk.verify(payload, TradingMode.DEMO));
        AuthUserContext.runAs("alice", approval.recheck());
        org.mockito.Mockito.doThrow(new IllegalStateException("ACCOUNT_FILLS_UNVERIFIED"))
                .when(dayRisk).requireVerifiedFills("alice","DEMO");
        assertThatThrownBy(() -> AuthUserContext.runAs("alice", approval.recheck()))
                .hasMessage("ACCOUNT_FILLS_UNVERIFIED");
        assertThatThrownBy(() -> AuthUserContext.runAs("bob", approval.recheck()))
                .hasMessage("ENTRY_OWNER_CHANGED");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"disable","owner","shadow","restart","budget"})
    void ordinaryAutoPermissionCannotSurviveASwitchDuringSubmission(String change) {
        var control = new com.example.quant.system.SystemControlService(
                new com.example.quant.config.TradingProperties(TradingMode.DEMO,true,60,false));
        AuthUserContext.runAs("alice", () -> {
            control.enableAutoTrade(BigDecimal.TEN);
            var permit = control.autoEntryPermit();
            try (var ignored = permit.activate()) {
                risk.requireEntriesEnabled();
                switch (change) {
                    case "disable" -> control.disableAutoTrade();
                    case "owner" -> control.selectTradingOwner("bob");
                    case "shadow" -> control.enableAutoTrade(BigDecimal.TEN, com.example.quant.system.AutoTradeRiskMode.NO_RISK);
                    case "restart" -> {control.disableAutoTrade(); control.enableAutoTrade(BigDecimal.TEN);}
                    case "budget" -> control.enableAutoTrade(BigDecimal.ONE);
                }
                assertThatThrownBy(risk::requireEntriesEnabled).hasMessage("AUTO_TRADE_AUTHORIZATION_CHANGED");
            }
            risk.requireEntriesEnabled();
            if ("owner".equals(change)) org.assertj.core.api.Assertions.assertThat(control.autoTradeEnabled()).isFalse();
        });
    }

    @Test
    void fixedIntentRechecksBothEquitiesAndRejectsChangedOrExpiredOrders() throws Exception {
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_INTENT_MISSING");
        var agent = fixed(System.currentTimeMillis());
        verifyEntry();
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("-200"));
        when(trades.settledAgentNet("alice", 1L, "DEMO")).thenReturn(new BigDecimal("-200"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("300"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        agent.setCumulativeRealizedPnlUsdt(BigDecimal.ZERO);
        when(trades.settledAgentNet("alice", 1L, "DEMO")).thenReturn(BigDecimal.ZERO);
        when(accounts.verifiedFunds()).thenReturn(funds("800"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        when(accounts.verifiedFunds()).thenReturn(funds("1000"));
        fixed(1);
        assertThatThrownBy(this::verifyEntry).hasMessageContaining("ENTRY_BOOK_STALE");
        payload.put("sz", "2");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_PAYLOAD_MISMATCH");
    }

    @Test
    void projectedLossMustFitBothDayLimits() throws Exception {
        var agent = fixed(System.currentTimeMillis());
        agent.setMaxDailyLossPct(new BigDecimal("0.5"));
        assertThatThrownBy(this::verifyEntry).hasMessage("AGENT_DAILY_LOSS_LIMIT");
        agent.setMaxDailyLossPct(new BigDecimal("4"));
        when(ledger.summary("alice")).thenReturn(new LedgerPnlService.Summary(null, null, null, null,
                new BigDecimal("-25"), "EXCHANGE_RECENT_LEDGER"));
        daily("-25", "0");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_DAILY_LOSS_LIMIT");
    }

    @Test
    void ordinaryEntryRequiresMatchingSubmittingOrderAndVerifiedLedger() {
        var row = mock(PendingOrderEntity.class);
        var order = mock(PendingOrder.class);
        when(orders.findByUserNameAndStatusIn(eq("alice"), anyCollection())).thenReturn(List.of(row));
        when(row.toDomain()).thenReturn(order);
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(order.id()).thenReturn(UUID.randomUUID());
        when(order.status()).thenReturn(OrderStatus.UNKNOWN_SUBMIT_STATUS);
        assertThatThrownBy(this::verifyEntry).hasMessage("ACCOUNT_ENTRY_UNRESOLVED");
        when(order.status()).thenReturn(OrderStatus.SUBMITTING);
        when(order.userConfirmed()).thenReturn(true);
        when(order.instId()).thenReturn(SYMBOL);
        when(order.clientOrderId()).thenReturn("entry1");
        when(order.side()).thenReturn("buy");
        when(order.orderType()).thenReturn("MARKET");
        when(order.leverage()).thenReturn(10);
        when(order.marginAmount()).thenReturn(new BigDecimal("80"));
        when(order.tdMode()).thenReturn("isolated");
        when(order.expireAt()).thenReturn(Instant.now().plusSeconds(60));
        when(order.executableContractQuantity()).thenReturn(BigDecimal.ONE);
        var price = new BigDecimal("80000");
        var stop = new BigDecimal("79200");
        when(order.canonicalExecutablePlan()).thenReturn(new CanonicalExecutablePlan(
                UUID.randomUUID(), SYMBOL, TradePlanType.OPEN_LONG, "v1", "v1",
                new CanonicalExecutablePlan.Entry(new BigDecimal("0.01"), BigDecimal.ONE, price),
                new CanonicalExecutablePlan.StopLoss(stop, stop, "mark", "tick"), List.of(),
                new CanonicalExecutablePlan.Risk(BigDecimal.TEN, new BigDecimal("8"), price,
                        new BigDecimal("9"), BigDecimal.ONE, Instant.now()), null,
                CanonicalExecutablePlan.CompilationStatus.ACCEPTED, List.of()));
        verifyEntry();
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("799"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ACCOUNT_GROSS_EXPOSURE_EXCEEDED");
        when(ledger.summary("alice")).thenReturn(null);
        assertThatThrownBy(this::verifyEntry).hasMessage("DAILY_LEDGER_SYNC_REQUIRED");
        payload.remove("attachAlgoOrds");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_STOP_MISMATCH");
    }

    private PendingOrder ordinary(String side, String estimated, String margin) {
        var row = mock(PendingOrderEntity.class);
        var order = mock(PendingOrder.class);
        when(orders.findByUserNameAndStatusIn(eq("alice"),anyCollection())).thenReturn(List.of(row));
        when(row.toDomain()).thenReturn(order);
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(order.id()).thenReturn(UUID.randomUUID());
        when(order.status()).thenReturn(OrderStatus.SUBMITTING);
        when(order.userConfirmed()).thenReturn(true);
        when(order.instId()).thenReturn(SYMBOL);
        when(order.clientOrderId()).thenReturn("entry1");
        when(order.side()).thenReturn(side);
        when(order.orderType()).thenReturn("MARKET");
        when(order.tdMode()).thenReturn("isolated");
        when(order.leverage()).thenReturn(10);
        when(order.marginAmount()).thenReturn(new BigDecimal(margin));
        when(order.expireAt()).thenReturn(Instant.now().plusSeconds(60));
        when(order.executableContractQuantity()).thenReturn(BigDecimal.ONE);
        boolean buy = "buy".equals(side);
        var stop = new BigDecimal(buy ? "79200" : "82000");
        payload.put("side",side);
        payload.put("attachAlgoOrds",List.of(Map.of("slTriggerPx",stop.toPlainString(),"slOrdPx","-1")));
        when(order.canonicalExecutablePlan()).thenReturn(new CanonicalExecutablePlan(UUID.randomUUID(),SYMBOL,
                buy ? TradePlanType.OPEN_LONG : TradePlanType.OPEN_SHORT, "v1","v1",
                new CanonicalExecutablePlan.Entry(new BigDecimal(".01"),BigDecimal.ONE,new BigDecimal("80000")),
                new CanonicalExecutablePlan.StopLoss(stop,stop,"mark","tick"),List.of(),
                new CanonicalExecutablePlan.Risk(BigDecimal.TEN,new BigDecimal("8"),new BigDecimal(estimated),
                        new BigDecimal("9"),BigDecimal.ONE,Instant.now()),null,
                CanonicalExecutablePlan.CompilationStatus.ACCEPTED,List.of()));
        return order;
    }

    private com.fasterxml.jackson.databind.JsonNode balance(String available, String cash) {
        var response = mapper.createObjectNode().put("code","0");
        response.putArray("data").addObject().put("totalEq","1000").put("availEq","1000")
                .putArray("details").addObject().put("ccy","USDT")
                .put("availEq",available).put("availBal",cash).put("cashBal","1000");
        return response;
    }

    @Test void sameEquityButReducedSpendableCashCannotPassSingleFeeAndBuffer() throws Exception {
        fixed(System.currentTimeMillis());
        var client = mock(OkxRestClient.class);
        risk = engine(new AccountSnapshotService(client),this::rules);
        when(client.privateGet("/api/v5/account/balance"))
                .thenReturn(balance("85","85"),balance("85","81"),balance(null,null));
        verifyEntry();
        // Margin alone is 80. The original single-symbol sizing also retains fees and a 2% buffer.
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_UNKNOWN");
        org.mockito.Mockito.verify(client,org.mockito.Mockito.times(3)).privateGet("/api/v5/account/balance");
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    @Test void ordinaryMarginUsesPersistedAndRecomputedBoundsAndOneNewResponseEachTime() {
        var order = ordinary("buy","81000","80");
        var client = mock(OkxRestClient.class);
        risk = engine(new AccountSnapshotService(client),this::rules);
        when(client.privateGet("/api/v5/account/balance"))
                .thenReturn(balance("81","1"),balance("80.9999999","900"),balance("81","81"),balance(null,"82"));
        verifyEntry();
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        when(order.marginAmount()).thenReturn(new BigDecimal("82"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        verifyEntry();
        org.mockito.Mockito.verify(client,org.mockito.Mockito.times(4)).privateGet("/api/v5/account/balance");
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    @Test void ordinaryShortRetainsHigherReferenceEvenWhenItsRiskPriceIsLower() {
        var order = ordinary("sell","79000","79");
        var client = mock(OkxRestClient.class);
        risk = engine(new AccountSnapshotService(client),this::rules);
        when(client.privateGet("/api/v5/account/balance")).thenReturn(balance("79.99","900"),balance("80","80"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        verifyEntry();
        when(order.leverage()).thenReturn(0);
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_MARGIN_UNKNOWN");
    }

    @Test void quoteDenominatedContractsNeverMultiplyQuoteFaceValueByTheEntirePrice() {
        ordinary("buy","80800","10");
        var client = mock(OkxRestClient.class);
        risk = engine(new AccountSnapshotService(client),s -> new OkxInstrumentRules(s,new BigDecimal("100"),
                "USDT",BigDecimal.ONE,BigDecimal.ONE,new BigDecimal(".1")));
        when(client.privateGet("/api/v5/account/balance")).thenReturn(balance("10.1","10.1"),balance("10.099","10"));
        verifyEntry();
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
    }

    private void daily(String net, String reserved) {
        when(dayRisk.read(eq("alice"), eq("DEMO"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(
                new AccountDayRisk.Snapshot(new BigDecimal(net), Map.of("ETH-USDT-SWAP", new BigDecimal(reserved))));
    }

    @Test
    void includesOutstandingRiskFromOtherPathAndKeepsAffordableEntry() throws Exception {
        fixed(System.currentTimeMillis()).setMaxDailyLossPct(new BigDecimal("4"));
        daily("-15", "9");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_DAILY_LOSS_LIMIT");
        daily("-15", "4");
        verifyEntry();
    }

    @Test
    void openStopAndFloatingLossUseLargerExposureOncePerSymbol() {
        var snapshot = new AccountDayRisk.Snapshot(new BigDecimal("-15"), Map.of(SYMBOL, new BigDecimal("9")));
        org.assertj.core.api.Assertions.assertThat(snapshot.lossWithPositions(Map.of(SYMBOL, new BigDecimal("4"))))
                .isEqualByComparingTo("24");
        org.assertj.core.api.Assertions.assertThat(snapshot.lossWithPositions(Map.of(SYMBOL, new BigDecimal("12"))))
                .isEqualByComparingTo("27");
        org.assertj.core.api.Assertions.assertThat(snapshot.reserved()).isEqualByComparingTo("9");
    }

    @Test
    void grossCapIncludesUncancelledRemainderExactlyOnceAndRequiresMatchingLiveHoldings() throws Exception {
        fixed(System.currentTimeMillis());
        String eth = "ETH-USDT-SWAP";
        var pending = new AccountDayRisk.Remainder(eth, "buy", new BigDecimal("25"),
                new BigDecimal("75"), new BigDecimal("4000"));
        when(dayRisk.read(eq("alice"), eq("DEMO"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(
                new AccountDayRisk.Snapshot(BigDecimal.ZERO, Map.of(eth, BigDecimal.ONE), List.of(pending)));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_PARTIAL_POSITION_UNKNOWN");
        org.springframework.test.util.ReflectionTestUtils.setField(risk, "bills",
                mock(com.example.quant.ledger.AccountBillLedgerService.class));
        var holding = new com.example.quant.account.dto.PositionSummary(eth,"long","25",new BigDecimal("4000"),
                BigDecimal.ZERO, null, null, "isolated", BigDecimal.TEN, null, new BigDecimal("1000"), null, "DEMO");
        when(positions.verifiedRiskPositions()).thenReturn(List.of(holding));
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("4799.99"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ACCOUNT_GROSS_EXPOSURE_EXCEEDED");
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("4800"));
        var approval = AuthUserContext.callAs("alice", () -> risk.verify(payload, TradingMode.DEMO));
        org.assertj.core.api.Assertions.assertThat((BigDecimal)approval.facts().get("workingNotional")).isEqualByComparingTo("3000");
        org.assertj.core.api.Assertions.assertThat((BigDecimal)approval.facts().get("projectedGross")).isEqualByComparingTo("4800");
    }

    @Test
    void aLaterFullFillOrCancellationStillRequiresMatchingPositionsOnBothSides() throws Exception {
        fixed(System.currentTimeMillis());
        String eth = "ETH-USDT-SWAP";
        org.springframework.test.util.ReflectionTestUtils.setField(risk, "bills",
                mock(com.example.quant.ledger.AccountBillLedgerService.class));
        var holding = new com.example.quant.account.dto.PositionSummary(eth,"long","25",new BigDecimal("4000"),
                BigDecimal.ZERO, null, null, "isolated", BigDecimal.TEN, null, new BigDecimal("1000"), null, "DEMO");
        when(positions.verifiedRiskPositions()).thenReturn(List.of(holding));
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("4799.99"));
        var longSide = new AccountDayRisk.Position(eth, "buy");
        var shortSide = new AccountDayRisk.Position(eth, "sell");
        for (var held : List.of(Map.of(longSide, new BigDecimal("100")), Map.of(longSide, new BigDecimal("12")),
                Map.of(shortSide, new BigDecimal("25")), Map.of(shortSide, BigDecimal.ONE, longSide, new BigDecimal("25")))) {
            when(dayRisk.read(eq("alice"), eq("DEMO"), any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                    .thenReturn(new AccountDayRisk.Snapshot(BigDecimal.ZERO, Map.of(eth,BigDecimal.ONE), List.of(), held));
            assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_PARTIAL_POSITION_UNKNOWN");
        }
        when(dayRisk.read(eq("alice"), eq("DEMO"), any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(new AccountDayRisk.Snapshot(BigDecimal.ZERO, Map.of(eth,BigDecimal.ONE), List.of(),
                        Map.of(longSide, new BigDecimal("25.0"))));
        verifyEntry();
    }

    @Test
    void partialFillKeepsWorkingRemainderUntilCancellationAndExcludesCurrentClaim() {
        var fills = mock(com.example.quant.ledger.TradeFillRepository.class);
        var claims = mock(com.example.quant.risk.DailyRiskEntryClaimRepository.class);
        var exchange = mock(com.example.quant.agent.execution.TradeOrderRepository.class);
        var view = new AccountDayRisk(fills, mock(com.example.quant.ledger.AccountBillRepository.class),
                mock(com.example.quant.account.ClosePositionRecordRepository.class), trades, claims, orders,
                mock(SingleSymbolExecutionFillRepository.class), symbol -> null, exchange);
        var row = mock(PendingOrderEntity.class);
        var order = mock(PendingOrder.class);
        when(row.getId()).thenReturn("pending");
        when(row.getUserName()).thenReturn("alice");
        when(row.getInstId()).thenReturn(SYMBOL);
        when(row.getStatus()).thenReturn("PROTECTION_SUBMITTED");
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(row.toDomain()).thenReturn(order);
        when(order.side()).thenReturn("buy");
        when(order.externalOrderId()).thenReturn("entry");
        when(order.executableContractQuantity()).thenReturn(BigDecimal.TEN);
        when(order.price()).thenReturn(new BigDecimal("4000"));
        when(orders.findByUserNameAndExchangeModeInAndStatusNotIn(eq("alice"), anyCollection(), anyCollection()))
                .thenReturn(List.of(row));
        var claim = new com.example.quant.risk.DailyRiskEntryClaimEntity();
        claim.setEntryKey("pending");
        claim.setExchangeMode("DEMO");
        claim.setReservedLossUsdt(new BigDecimal("9"));
        when(claims.findByUserNameAndExchangeModeInAndOutcomeRecordedFalse(eq("alice"), anyCollection()))
                .thenReturn(List.of(claim));
        var fill = new com.example.quant.ledger.TradeFillEntity();
        fill.setTradeId("t");
        fill.setUserName("alice");
        fill.setExchangeMode("DEMO");
        fill.setInstId(SYMBOL);
        fill.setOrdId("entry");
        fill.setPendingOrderId("pending");
        fill.setSide("buy");
        fill.setFillSize(new BigDecimal("2"));
        fill.setFillTime(Instant.parse("2026-11-01T00:00:00Z"));
        fill.setFeeCurrency("USDT");
        fill.setFee(BigDecimal.ZERO);
        fill.setFillPnl(BigDecimal.ZERO);
        when(fills.findByUserNameAndExchangeMode("alice", "DEMO")).thenReturn(List.of(fill));
        var day = java.time.LocalDate.of(2026, 11, 1);
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).reserved())
                .isEqualByComparingTo("9");
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, "pending").reserved()).isZero();
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).remainders()).singleElement()
                .satisfies(r -> org.assertj.core.api.Assertions.assertThat(r.unfilled()).isEqualByComparingTo("8"));
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, "pending").remainders()).isEmpty();
        var cancelled = new com.example.quant.agent.execution.TradeOrderEntity();
        cancelled.setPendingOrderId("pending");
        cancelled.setStatus("PARTIALLY_FILLED_CANCELED");
        cancelled.setFilledSize(new BigDecimal("2"));
        when(exchange.findFirstByUserNameAndOkxOrdIdAndExchangeMode("alice", "entry", "DEMO"))
                .thenReturn(java.util.Optional.of(cancelled));
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).reserved())
                .isEqualByComparingTo("1.8");
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).remainders()).isEmpty();
        var key = new AccountDayRisk.Position(SYMBOL, "buy");
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).holdings().get(key))
                .isEqualByComparingTo("2");
        fill.setFillSize(BigDecimal.TEN);
        var full = view.read("alice", "DEMO", day, null);
        org.assertj.core.api.Assertions.assertThat(full.remainders()).isEmpty();
        org.assertj.core.api.Assertions.assertThat(full.holdings().get(key)).isEqualByComparingTo("10");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"895","896","897","daily","lowCash","failed","prefetchFailed"})
    void boundPositionRequiresFreshFundsAfterFundingAndDayRisk(String after) throws Exception {
        var bills = mock(com.example.quant.ledger.AccountBillLedgerService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(risk, "bills", bills);
        String eth = "ETH-USDT-SWAP";
        var holding = new com.example.quant.account.dto.PositionSummary(eth,"long","25",new BigDecimal("4000"),
                BigDecimal.ZERO,null,null,"isolated",BigDecimal.TEN,null,new BigDecimal("1000"),null,"DEMO");
        when(positions.verifiedRiskPositions()).thenReturn(List.of(holding));
        var refreshed = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(i -> { refreshed.set(true); return null; })
                .when(bills).refreshFunding(eq("alice"),eq("DEMO"),any());
        var dayRead = new java.util.concurrent.atomic.AtomicBoolean();
        when(dayRisk.read(eq("alice"),eq("DEMO"),any(),org.mockito.ArgumentMatchers.isNull())).thenAnswer(i -> {
            org.junit.jupiter.api.Assertions.assertTrue(refreshed.get());
            dayRead.set(true);
            // 8.96 + 1 + 16.94 = 26.90, between the daily budgets at 896 and 897.
            BigDecimal realized = after.equals("daily") ? new BigDecimal("-16.94") : BigDecimal.ONE.negate();
            return new AccountDayRisk.Snapshot(realized,Map.of(eth,BigDecimal.ONE),List.of(),
                    Map.of(new AccountDayRisk.Position(eth,"buy"),new BigDecimal("25")));
        });
        when(accounts.verifiedFunds()).thenAnswer(i -> {
            if (!dayRead.get()) {
                if (after.equals("prefetchFailed")) throw new IllegalStateException("PREFETCH_UNAVAILABLE");
                return funds(after.equals("daily") ? "897" : "896");
            }
            org.junit.jupiter.api.Assertions.assertTrue(AuthUserContext.requiresBoundOkxAccount());
            return switch (after) {
                case "daily", "prefetchFailed" -> funds("896");
                case "failed" -> throw new IllegalStateException("LATEST_FUNDS_UNAVAILABLE");
                case "lowCash" -> new AccountSnapshotService.VerifiedFunds(new BigDecimal("896"),BigDecimal.ONE,BigDecimal.ONE);
                default -> funds(after);
            };
        });
        fixed(System.currentTimeMillis());
        AuthUserContext.withBoundOkxAccount("alice", () -> {
            var rejection = switch (after) {
                case "895" -> "ENTRY_SINGLE_LOSS_LIMIT";
                case "daily" -> "ENTRY_DAILY_LOSS_LIMIT";
                case "prefetchFailed" -> "PREFETCH_UNAVAILABLE";
                case "lowCash" -> "ENTRY_AVAILABLE_BALANCE_INSUFFICIENT";
                case "failed" -> "LATEST_FUNDS_UNAVAILABLE";
                default -> null;
            };
            if (rejection != null) {
                assertThatThrownBy(() -> risk.verify(payload, TradingMode.DEMO)).hasMessage(rejection);
            } else {
                var approval = risk.verify(payload, TradingMode.DEMO);
                approval.recheck().run();
                org.assertj.core.api.Assertions.assertThat((BigDecimal)approval.facts().get("equity")).isEqualByComparingTo(after);
                org.assertj.core.api.Assertions.assertThat((BigDecimal)approval.facts().get("estimatedLoss")).isEqualByComparingTo("8.96");
            }
            return null;
        });
        org.mockito.Mockito.verify(accounts,org.mockito.Mockito.times(after.equals("prefetchFailed") ? 1 : 2)).verifiedFunds();
    }

    @Test void boundFinalRiskReadsOverlapAndDrainBeforeReturningOnFailure() throws Exception {
        fixed(System.currentTimeMillis());
        var overlap = new java.util.concurrent.CountDownLatch(2);
        var fundsFinished = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(ignored -> {
            org.assertj.core.api.Assertions.assertThat(AuthUserContext.requiresBoundOkxAccount()).isTrue();
            org.assertj.core.api.Assertions.assertThat(AuthUserContext.currentUsername()).contains("alice");
            overlap.countDown();
            org.assertj.core.api.Assertions.assertThat(overlap.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return List.of();
        }).when(positions).verifiedRiskPositions();
        org.mockito.Mockito.doAnswer(ignored -> {
            org.assertj.core.api.Assertions.assertThat(AuthUserContext.requiresBoundOkxAccount()).isTrue();
            org.assertj.core.api.Assertions.assertThat(AuthUserContext.currentUsername()).contains("alice");
            overlap.countDown();
            org.assertj.core.api.Assertions.assertThat(overlap.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return funds("1000");
        }).when(accounts).verifiedFunds();
        AuthUserContext.withBoundOkxAccount("alice", () -> {
            com.example.quant.crypto.OkxEntryRead.within(() -> java.util.concurrent.TimeUnit.SECONDS.toNanos(2), () -> {
                risk.verify(payload, TradingMode.DEMO);
                return null;
            });
            return null;
        });

        // Verify OkxEntryRead TTL window is propagated into the funds worker thread and expiry blocks immediately.
        var fundsWindowSeen = new java.util.concurrent.atomic.AtomicReference<java.time.Duration>();
        org.mockito.Mockito.doAnswer(ignored -> List.of()).when(positions).verifiedRiskPositions();
        org.mockito.Mockito.doAnswer(ignored -> {
            fundsWindowSeen.set(com.example.quant.crypto.EntryReadProbe.remaining());
            return funds("1000");
        }).when(accounts).verifiedFunds();
        AuthUserContext.withBoundOkxAccount("alice", () ->
                com.example.quant.crypto.OkxEntryRead.within(() -> java.util.concurrent.TimeUnit.SECONDS.toNanos(3), () -> {
                    risk.verify(payload, TradingMode.DEMO);
                    return null;
                }));
        org.assertj.core.api.Assertions.assertThat(fundsWindowSeen.get()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(com.example.quant.crypto.EntryReadProbe.remaining()).isNull();

        // Verify funds failure is rethrown after dayRisk check when positions succeeded.
        org.mockito.Mockito.doAnswer(ignored -> List.of()).when(positions).verifiedRiskPositions();
        org.mockito.Mockito.doAnswer(ignored -> {
            throw new IllegalStateException("FUNDS_UNAVAILABLE");
        }).when(accounts).verifiedFunds();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AuthUserContext.withBoundOkxAccount("alice", () -> {
            risk.verify(payload, TradingMode.DEMO);
            return null;
        })).hasMessage("FUNDS_UNAVAILABLE");

        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(ignored -> {
            started.countDown();
            org.assertj.core.api.Assertions.assertThat(release.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            fundsFinished.set(true);
            return funds("1000");
        }).when(accounts).verifiedFunds();
        org.mockito.Mockito.doAnswer(ignored -> {
            org.assertj.core.api.Assertions.assertThat(started.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            throw new IllegalStateException("POSITIONS_UNAVAILABLE");
        }).when(positions).verifiedRiskPositions();
        var exec = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var future = exec.submit(() -> AuthUserContext.withBoundOkxAccount("alice", () -> {
                risk.verify(payload, TradingMode.DEMO);
                return null;
            }));
            org.assertj.core.api.Assertions.assertThat(started.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> future.get(80, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> future.get(3, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseMessage("POSITIONS_UNAVAILABLE");
            org.assertj.core.api.Assertions.assertThat(fundsFinished.get()).isTrue();
        } finally {
            release.countDown();
            exec.shutdownNow();
        }
    }
}

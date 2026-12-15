package com.example.quant.agent.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SingleSymbolLiveEntryTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final TradingAgentRepository agents = mock(TradingAgentRepository.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final OkxInstrumentRules rules = new OkxInstrumentRules(SYMBOL, new BigDecimal("0.01"), "BTC",
            new BigDecimal("0.1"), new BigDecimal("0.2"), new BigDecimal("0.1"), 100, new BigDecimal("5000"));
    private final SingleSymbolLiveEntry service = new SingleSymbolLiveEntry(rest, gateway, () -> OkxPositionMode.NET, agents, mapper);
    private final List<Map<String, Object>> submissions = new ArrayList<>();

    @BeforeEach
    void prepare() throws Exception {
        agent.setId(1L);
        agent.setUserName("wallet");
        agent.setAllocatedBudgetUsdt(new BigDecimal("50000"));
        when(rest.publicGet(contains("position-tiers"))).thenReturn(response(tier("0", "50000", "0.003", "100")));
        when(rest.publicGet(contains("mark-price"))).thenAnswer(call -> response(Map.of("instId", SYMBOL,
                "markPx", "80000", "ts", System.currentTimeMillis())));
        when(rest.publicGet(contains("/market/books"))).thenAnswer(call -> response(Map.of("asks", List.of(List.of("80001", "999")),
                "bids", List.of(List.of("80000", "999")), "ts", System.currentTimeMillis())));
        JsonNode empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        when(rest.privateGet(contains("/account/positions?"))).thenReturn(empty);
        when(rest.privateGet(contains("/trade/orders-pending?"))).thenReturn(empty);
        when(rest.privateGet(contains("/trade/orders-algo-pending?"))).thenReturn(empty);
        when(rest.tradingMode()).thenReturn(com.example.quant.config.TradingMode.DEMO);
        when(rest.privateGet(contains("max-size"))).thenReturn(response(Map.of("instId", SYMBOL, "maxBuy", "2", "maxSell", "9.99")));
        when(rest.privateGet(contains("balance"))).thenReturn(response(Map.of("totalEq", "34000",
                "details", List.of(Map.of("ccy", "USDT", "availBal", "34000")))));
        when(gateway.setLeverage(any())).thenAnswer(call -> response(call.<Map<String,String>>getArgument(0)));
        when(gateway.queryOrder(any())).thenAnswer(call -> {
            Map<String, String> key = call.getArgument(0);
            return response(Map.of("instId", SYMBOL, "clOrdId", key.get("clOrdId"), "ordId", "10001",
                    "state", "filled", "accFillSz", submissions.get(submissions.size() - 1).get("sz"), "avgPx", "80001"));
        });
    }

    private static Map<String, String> tier(String min, String max, String mmr, String leverage) {
        return Map.of("instFamily", "BTC-USDT", "minSz", min, "maxSz", max, "mmr", mmr, "maxLever", leverage);
    }

    private void acceptOrder() {
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            submissions.add(call.getArgument(0));
            return response(Map.of("ordId", "10001", "sCode", "0"));
        });
    }

    private JsonNode response(Map<String, ?> row) {
        return mapper.valueToTree(Map.of("code", "0", "data", List.of(row)));
    }

    private SingleSymbolLiveEntry.Fill open() {
        return service.open(agent, SYMBOL, "short", new BigDecimal("50000"), new BigDecimal("80000"),
                new BigDecimal("80320"), service.policyFor(agent, SYMBOL), "model", "reason", new SingleSymbolAiAdvisor.Signal("AI", "LONG", AgentEntryDirection.REVERSE), rules, List.of(100, 50));
    }

    @Test
    void definiteInsufficientMarginRefreshesAndSubmitsOnceAtSmallerSize() {
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            submissions.add(call.getArgument(0));
            assertNotNull(agent.getPendingEntryJson());
            if (submissions.size() == 1) throw new OkxApiRejectedException("sCode=51008");
            return response(Map.of("ordId", "10001", "sCode", "0"));
        });
        var fill = open();
        assertEquals("9.9", submissions.get(0).get("sz"));
        assertEquals("9.7", submissions.get(1).get("sz"));
        assertNotEquals(submissions.get(0).get("clOrdId"), submissions.get(1).get("clOrdId"));
        assertEquals(new BigDecimal("9.7"), fill.quantity());
        assertFalse(submissions.get(0).containsKey("posSide"));
        assertEquals(new BigDecimal("80320.0"), fill.intent().sl());
        assertEquals("mark", mapper.valueToTree(submissions.get(1)).path("attachAlgoOrds").path(0).path("slTriggerPxType").asText());
        assertEquals("SYSTEM_FALLBACK", ExitPolicy.fromJson(fill.intent().exitPolicyJson()).feeSource());
        verify(rest, times(2)).privateGet("/api/v5/account/max-size?instId=BTC-USDT-SWAP&tdMode=isolated&leverage=100");
        verify(rest, times(2)).privateGet("/api/v5/account/balance");
    }

    @Test
    void persistenceConflictBeforeIntentCommitPreventsSubmission() {
        when(agents.flushRevision(agent)).thenThrow(new org.springframework.dao.OptimisticLockingFailureException("paused"));
        assertThrows(SingleSymbolLiveEntry.IntentPersistenceException.class, this::open);
        verify(gateway, never()).placeOrder(any(), any());
        verify(agents, times(1)).flushRevision(agent);
    }

    @Test
    void transportTimeoutKeepsOriginalIntentAcrossRestartAndRejectsForeignReadback() {
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            submissions.add(call.getArgument(0));
            throw new IllegalStateException("timeout");
        });
        doReturn(response(Map.of("clOrdId", "foreign", "instId", SYMBOL, "ordId", "9"))).when(gateway).queryOrder(any());
        assertThrows(IllegalStateException.class, this::open);
        var restarted = new SingleSymbolLiveEntry(rest, gateway, () -> OkxPositionMode.NET, agents, mapper);
        var pending = restarted.pending(agent);
        assertEquals(submissions.get(0).get("clOrdId"), pending.id());
        assertEquals(new SingleSymbolAiAdvisor.Signal("AI", "LONG", AgentEntryDirection.REVERSE), pending.signal());
        doReturn(response(Map.of("instId", SYMBOL, "clOrdId", pending.id(), "ordId", "11",
                "state", "partially_filled", "avgPx", "80001", "accFillSz", "3.2"))).when(gateway).queryOrder(any());
        var fill = restarted.reconcile(pending);
        assertFalse(fill.terminal());
        assertEquals(new BigDecimal("3.2"), fill.quantity());
        verify(gateway, times(1)).placeOrder(any(), any());
    }

    @Test
    void usesAccountFeeInFrozenSnapshotAndResolvesItOnlyOnceAcrossRetries() {
        var policies = mock(ExitPolicyResolver.class);
        var actual = new ExitPolicyResolver().resolve(agent, SYMBOL).withFeePct(new BigDecimal("0.055"));
        when(policies.describeForAccount(agent, SYMBOL)).thenReturn(new ExitPolicyResolver.Resolved(actual, Map.of()));
        var scoped = new SingleSymbolLiveEntry(rest, gateway, () -> OkxPositionMode.LONG_SHORT, agents, mapper, policies);
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            submissions.add(call.getArgument(0));
            var frozen = ExitPolicy.fromJson(scoped.pending(agent).exitPolicyJson());
            assertEquals("OKX_ACCOUNT_TAKER", frozen.feeSource());
            assertEquals(0, actual.costFraction().compareTo(frozen.costFraction()));
            if (submissions.size() == 1) throw new OkxApiRejectedException("sCode=51008");
            return response(Map.of("ordId", "10001", "sCode", "0"));
        });
        var fill = scoped.open(agent, SYMBOL, "short", new BigDecimal("50000"), null, null, scoped.policyFor(agent, SYMBOL), "model", "reason", null, rules, List.of(50));
        assertEquals("short", submissions.get(1).get("posSide"));
        assertEquals(0, fill.quantity().compareTo(new BigDecimal("9.7")));
        verify(policies).describeForAccount(agent, SYMBOL);
        verify(rest, times(2)).publicGet(contains("/market/books"));
        verify(rest, times(2)).publicGet(contains("mark-price"));
    }

    @Test
    void displayedDepthWithinSlippageConstrainsMarketOrder() {
        doAnswer(call -> response(Map.of("bids", List.of(List.of("80000", "0.5"), List.of("79992", "0.8"),
                List.of("79991", "100")), "ts", System.currentTimeMillis()))).when(rest).publicGet(contains("/market/books"));
        acceptOrder();
        assertEquals(0, open().intent().size().compareTo(new BigDecimal("1.3")));
    }

    @Test
    void newAutoLongRebasesStopOntoFreshAskAndCapsSizeByEquity() {
        agent.setAllocatedBudgetUsdt(new BigDecimal("200"));
        acceptOrder();
        var fill = service.open(agent, SYMBOL, "long", new BigDecimal("50000"), new BigDecimal("100"),
                new BigDecimal("99"), service.policyFor(agent, SYMBOL), "model", "reason", null, rules, List.of(10));
        assertEquals(0, new BigDecimal("80001").compareTo(fill.intent().price()));
        assertEquals(0, new BigDecimal("79200.9").compareTo(fill.intent().sl()));
        assertEquals(0, new BigDecimal("0.2").compareTo(fill.intent().size()));
    }

    @ParameterizedTest
    @CsvSource({"100,50000,0", "50000,200,-100"})
    void smallerEquityLimitsRiskIncludingRoundTripCosts(String account, String budget, String pnl) {
        agent.setAllocatedBudgetUsdt(new BigDecimal(budget));
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal(pnl));
        doReturn(response(Map.of("totalEq", account, "details", List.of(Map.of("ccy","USDT","availBal","100")))))
                .when(rest).privateGet(contains("balance"));
        acceptOrder();
        // One contract risks 3.20 price loss plus 0.96 in costs. 0.3 contracts would exceed 1 USDT.
        assertEquals(0, new BigDecimal("0.2").compareTo(open().intent().size()));
    }

    @Test
    void missingEquityOrUnaffordableMinimumBlocksBeforeLeverage() {
        agent.setAllocatedBudgetUsdt(new BigDecimal("80"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open)
                .getMessage().contains("ENTRY_LOSS_MIN_SIZE"));
        doReturn(response(Map.of("details", List.of(Map.of("ccy","USDT","availBal","34000")))))
                .when(rest).privateGet(contains("balance"));
        assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open);
        verify(gateway, never()).setLeverage(any());
        verify(gateway, never()).placeOrder(any(), any());
        assertNull(agent.getPendingEntryJson());
    }

    @ParameterizedTest
    @CsvSource({"600, 18", "-300, 7.8"})
    void maxContractsTracksCurrentEquityIncludingRealizedPnl(BigDecimal realizedPnl, BigDecimal expectedContracts) {
        agent.setAllocatedBudgetUsdt(new BigDecimal("1000"));
        agent.setCumulativeRealizedPnlUsdt(realizedPnl);
        var plan = SingleSymbolEntryRisk.plan(agent, SYMBOL, "long", new BigDecimal("80000"), rules,
                service.policyFor(agent, SYMBOL), null, null, 10);
        assertEquals(0, expectedContracts.compareTo(plan.maxContracts()));
    }

    @ParameterizedTest
    @CsvSource({"0.6,6.7", "0.3,3.3", "0.01,1.1", "2,11.2"})
    void riskMultiplierScalesBufferedNotionalOnEitherSide(double multiplier, BigDecimal expectedContracts) {
        agent.setAllocatedBudgetUsdt(new BigDecimal("1000"));
        var policy = service.policyFor(agent, SYMBOL);
        BigDecimal entry = new BigDecimal("80000");
        for (String side : List.of("long", "short")) {
            var plan = SingleSymbolEntryRisk.plan(agent, SYMBOL, side, entry, rules, policy, null, null, 10, multiplier);
            assertEquals(0, expectedContracts.compareTo(plan.maxContracts()));
        }
    }

    @Test
    void rejectsSizeBelowMinimumAfterMarginBuffer() {
        agent.setAllocatedBudgetUsdt(new BigDecimal("17"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () ->
                SingleSymbolEntryRisk.plan(agent, SYMBOL, "short", new BigDecimal("80000"), rules,
                        service.policyFor(agent, SYMBOL), null, null, 10)).getMessage().contains("ENTRY_RISK_MIN_SIZE"));
    }

    @Test
    void retriesLowerLeverageBeforeUpdatingAccountAndUsesCorrectQuantityTierAtBoundary() {
        JsonNode tiers = mapper.valueToTree(Map.of("code", "0", "data", List.of(
                tier("0", "9.9", "0.003", "100"), tier("9.9", "10000", "0.010", "50"))));
        when(rest.publicGet(contains("position-tiers"))).thenReturn(tiers);
        acceptOrder();
        var intent = open().intent();
        assertEquals(50, intent.leverage());
        assertEquals(0, new BigDecimal("1.5").compareTo(ExitPolicy.fromJson(intent.exitPolicyJson()).tp1R()));
        assertTrue(intent.reason().contains("杠杆50x止盈按ROE校准"));
        assertEquals(intent.exitPolicyJson(), service.pending(agent).exitPolicyJson());
        verify(gateway, never()).setLeverage(argThat(body -> "100".equals(body.get("lever"))));
        verify(gateway).setLeverage(argThat(body -> "50".equals(body.get("lever"))));
    }

    @Test
    void manualLockConflictRetriesTheLowerTierBeforeAnyExchangeWrite() {
        new ExitPolicyResolver().setOverrides(agent, SYMBOL, Map.of("rPct", "0.40", "stage1LockR", "0.80", "stage2LockR", "1"));
        acceptOrder();
        var intent = open().intent();
        var frozen = ExitPolicy.fromJson(intent.exitPolicyJson());
        assertEquals(50, intent.leverage());
        assertEquals(0, new BigDecimal("0.80").compareTo(frozen.stage1LockR()));
        assertEquals(0, new BigDecimal("1.5").compareTo(frozen.tp1R()));
        verify(gateway, never()).setLeverage(argThat(body -> "100".equals(body.get("lever"))));
    }

    @Test
    void missingTierStaleMarkOrOccupiedSymbolCannotWriteLeverageOrSubmit() {
        doReturn(response(tier("100", "500", "0.01", "50"))).when(rest).publicGet(contains("position-tiers"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_TIER_UNKNOWN"));
        doReturn(response(tier("0", "500", "0.003", "100"))).when(rest).publicGet(contains("position-tiers"));
        doReturn(response(Map.of("instId", SYMBOL, "markPx", "80000", "ts", "1"))).when(rest).publicGet(contains("mark-price"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_MARK_STALE"));
        doReturn(response(Map.of("instId", SYMBOL, "pos", "2"))).when(rest).privateGet(contains("/account/positions?"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_EXISTING_POSITION"));
        verifyNoInteractions(gateway);
        verify(agents, never()).flushRevision(any());
    }

    @Test
    void staleBookAndUnconfirmedLeverageCannotSubmit() {
        var book = response(Map.of("bids", List.of(List.of("80000", "100")), "ts", 1));
        doReturn(book).when(rest).publicGet(contains("/market/books"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_BOOK_STALE"));
        doAnswer(call -> response(Map.of("bids", List.of(List.of("80000", "100")), "ts", System.currentTimeMillis())))
                .when(rest).publicGet(contains("/market/books"));
        doReturn(response(Map.of("instId", SYMBOL, "mgnMode", "isolated", "posSide", "long", "lever", "100")))
                .when(gateway).setLeverage(any());
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_LEVERAGE_UNCONFIRMED"));
        verify(gateway, never()).placeOrder(any(), any());
        verify(agents, never()).flushRevision(any());
    }

    @Test
    void longAndShortLiquidationMustLeaveStopAndMarkOnCorrectSide() {
        var resolver = new ExitPolicyResolver();
        var bounds = new SingleSymbolEntryRisk.Tier(new BigDecimal("0.01"), BigDecimal.valueOf(100));
        for (String side : List.of("long", "short")) {
            var plan = SingleSymbolEntryRisk.plan(agent, SYMBOL, side, new BigDecimal("80000"), rules, resolver.resolve(agent, SYMBOL), null, null, 10);
            var fresh = new SingleSymbolEntryRisk.Mark(plan.entry(), System.currentTimeMillis());
            assertTrue(SingleSymbolEntryRisk.liquidationSafe(plan, 10, bounds, fresh));
            assertFalse(SingleSymbolEntryRisk.liquidationSafe(plan, 100, bounds, fresh));
            assertFalse(SingleSymbolEntryRisk.liquidationSafe(plan, 10, bounds,
                    new SingleSymbolEntryRisk.Mark(plan.stop(), fresh.timestamp())));
        }
    }

    @Test
    void tooTightSignalsWidenOutwardForLongAndShortAndRetainAnExactBoundary() {
        var policy = service.policyFor(agent, SYMBOL).withRiskPct(new BigDecimal("0.40"))
                .withFeePct(new BigDecimal("0.09")); // C = 0.20%, 3C = 0.60%
        for (String side : List.of("long", "short")) {
            boolean isLong = side.equals("long");
            BigDecimal suggestedStop = new BigDecimal(isLong ? "99.8" : "100.2");
            var aligned = SingleSymbolEntryRisk.plan(agent, SYMBOL, side, new BigDecimal("100"), rules, policy,
                    new BigDecimal("100"), suggestedStop, 10);
            assertEquals(0, aligned.policy().rPct().compareTo(new BigDecimal("0.6")));
            var fresh = SingleSymbolEntryRisk.plan(agent, SYMBOL, side, new BigDecimal("102"), rules, policy,
                    new BigDecimal("100"), suggestedStop, 10);
            assertEquals(0, fresh.stop().compareTo(new BigDecimal(isLong ? "101.3" : "102.7")));
            assertTrue(fresh.policy().rPct().compareTo(new BigDecimal("0.6")) > 0);
            var fallback = SingleSymbolEntryRisk.plan(agent, SYMBOL, side, new BigDecimal("102"), rules, policy,null,null, 10);
            assertEquals(fresh.stop(), fallback.stop());
        }
    }

    @Test
    void nonPositiveNetFirstTargetStillRejectsBeforeWrites() {
        new ExitPolicyResolver().setOverrides(agent, SYMBOL, Map.of("tp1R", "0.30"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains("ENTRY_TP1_COST"));
        verifyNoInteractions(gateway);
    }

    @Test
    void pendingExposureIncreasingOrUnreadableAlgosBlockEntryButConfirmedReducersDoNot() {
        var pending = Map.of("instId", SYMBOL, "instType", "SWAP", "ordType", "trigger", "side", "sell", "posSide", "net", "reduceOnly", "false");
        doReturn(response(pending)).when(rest).privateGet(contains("ordType=trigger"));
        assertThatEntrySkip("ENTRY_PENDING_ALGO");
        doReturn(null).when(rest).privateGet(contains("ordType=trigger"));
        assertThatEntrySkip("ENTRY_ALGO_UNKNOWN");
        verifyNoInteractions(gateway);
        var reducing = new java.util.HashMap<>(pending);
        reducing.put("reduceOnly", "true");
        doReturn(response(reducing)).when(rest).privateGet(contains("ordType=trigger"));
        acceptOrder();
        assertEquals("DEMO", open().intent().exchangeMode());
    }

    private void assertThatEntrySkip(String reason) {
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open).getMessage().contains(reason));
    }

    @Test
    void secondPageOfPendingAlgosAndUnknownHedgeSideAreChecked() {
        var page = mapper.createArrayNode();
        for (int i=1; i<=100; i++) page.addObject().put("instId",SYMBOL).put("instType","SWAP").put("ordType","twap")
                .put("posSide","short").put("side","buy").put("algoId",Integer.toString(i));
        var response = mapper.createObjectNode().put("code","0");
        response.set("data",page);
        doReturn(response).when(rest).privateGet(endsWith("ordType=twap&limit=100"));
        doReturn(response(Map.of("instId",SYMBOL,"instType","SWAP","ordType","twap","posSide","net","side","buy")))
                .when(rest).privateGet(endsWith("ordType=twap&limit=100&after=100"));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () ->
                SingleSymbolEntryRisk.requireFlat(rest,SYMBOL,OkxPositionMode.LONG_SHORT)).getMessage().contains("ENTRY_PENDING_ALGO"));
    }

    @Test
    void pendingDemoIntentCannotReconcileOrRetireAgainstLiveExchange() {
        acceptOrder();
        var intent = open().intent();
        clearInvocations(gateway);
        when(rest.tradingMode()).thenReturn(com.example.quant.config.TradingMode.LIVE);
        assertTrue(assertThrows(IllegalStateException.class, () -> service.reconcile(intent)).getMessage().contains("EXCHANGE_MODE_MISMATCH"));
        verifyNoInteractions(gateway);
    }

    @Test
    void oldIntentWithoutPolicyStillReconcilesByOriginalIdAndSize() throws Exception {
        var legacy = new SingleSymbolLiveEntry.Intent("SS1", SYMBOL, "short", 10, BigDecimal.TEN,
                new BigDecimal("80000"), new BigDecimal("79000"), new BigDecimal("81000"), "old", "old", null);
        var json = mapper.valueToTree(legacy);
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("exitPolicyJson");
        agent.setPendingEntryJson(mapper.writeValueAsString(json));
        var intent = service.pending(agent);
        assertNull(intent.exitPolicyJson());
        doReturn(response(Map.of("instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", "filled",
                "accFillSz", "10", "avgPx", "80000"))).when(gateway).queryOrder(any());
        assertTrue(service.reconcile(intent).terminal());
        verify(gateway, never()).placeOrder(any(), any());
        verifyNoInteractions(rest);
    }

    @Test
    void capsWalletWithLeveragedFeeAndEnforcesMinimumAndMarketMaximum() {
        BigDecimal price = new BigDecimal("80000");
        BigDecimal cap = new BigDecimal("99999");
        BigDecimal fee = new BigDecimal("0.0005");
        BigDecimal budget = new BigDecimal("50000");
        BigDecimal available = new BigDecimal("34000");
        assertEquals(0, new BigDecimal("3966.6").compareTo(
                SingleSymbolLiveEntry.size(rules, budget, available, price, 100, fee, cap)));
        assertEquals(0, new BigDecimal("5000").compareTo(
                SingleSymbolLiveEntry.size(rules, budget, budget, price, 100, fee, cap)));
        assertEquals(0, SingleSymbolLiveEntry.size(rules, budget, available, price, 100, fee, new BigDecimal("0.19")).signum());
    }
}

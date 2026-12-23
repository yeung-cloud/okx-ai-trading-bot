package com.example.quant.agent.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        when(gateway.setEntryLeverage(any(), anyString())).thenAnswer(call -> response(call.<Map<String,String>>getArgument(0)));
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
            Map<String, Object> submitted = call.getArgument(0);
            submissions.add(submitted);
            return response(Map.of("instId", SYMBOL, "ordId", "10001", "sCode", "0",
                    "clOrdId", submitted.get("clOrdId")));
        });
    }

    private JsonNode response(Map<String, ?> row) {
        return mapper.valueToTree(Map.of("code", "0", "data", List.of(row)));
    }

    private SingleSymbolLiveEntry.Fill open() {
        return service.open(agent, SYMBOL, "short", new BigDecimal("50000"), new BigDecimal("80000"),
                new BigDecimal("80320"), service.policyFor(agent, SYMBOL), "model", "reason", new SingleSymbolAiAdvisor.Signal("AI", "LONG", AgentEntryDirection.REVERSE), rules, List.of(100, 50));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"balance", "trigger", "positions", "orders-pending"})
    void stopsNewReadsAsSoonAsSignalTtlIsExceeded(String phase) {
        var now = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(now);
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                1, new BigDecimal("0.25"), clock::get);
        doAnswer(call -> {
            clock.set(now.plusMillis(1001));
            return "balance".equals(phase) ? response(Map.of("totalEq", "34000",
                    "details", List.of(Map.of("ccy", "USDT", "availBal", "34000"))))
                    : mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        }).when(rest).privateGet(contains(phase));
        var failure = assertThrows(SingleSymbolEntryRisk.SignalChanged.class,
                () -> AuthUserContext.withBoundOkxAccount("wallet", () -> openWithWindow(window)));
        assertTrue(failure.getMessage().startsWith("ENTRY_SIGNAL_STALE"));
        if (phase.equals("balance")) verify(rest, never()).privateGet(contains("/trade/orders-algo-pending?"));
        if (phase.equals("trigger")) verify(rest, never()).privateGet(contains("ordType=chase"));
        if (phase.equals("positions")) verify(rest, never()).privateGet(contains("/trade/orders-pending?"));
        verify(rest, never()).publicGet(contains("/market/books"));
        verifyNoInteractions(gateway);
        assertNull(agent.getPendingEntryJson());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"expired","disconnected","owner"})
    void limiterDelayMustInvalidateTheLeverageRequestBeforeItChangesTheAccount(String change) {
        var received = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(received);
        var healthy = new java.util.concurrent.atomic.AtomicBoolean(true);
        var window = new SingleSymbolEntryRisk.SignalWindow(received,received,received,received.minusSeconds(15),
                5,new BigDecimal("0.25"),clock::get,healthy::get);
        var sent = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (change.equals("expired")) clock.set(received.plusSeconds(6));
            if (change.equals("disconnected")) healthy.set(false);
            Runnable recheck = () -> com.example.quant.okxtrade.EntryObservation.requireCurrent(SYMBOL);
            if (change.equals("owner")) AuthUserContext.runAs("other", recheck);
            else recheck.run();
            sent.incrementAndGet();
            return response(call.<Map<String,String>>getArgument(0));
        }).when(gateway).setEntryLeverage(any(),anyString());
        AuthUserContext.runAs("wallet",() -> {
            var failure = assertThrows(RuntimeException.class, () -> openWithWindow(window));
            assertTrue(failure.getMessage().contains(change.equals("owner") ? "ENTRY_SCOPE_CHANGED" : "ENTRY_SIGNAL_STALE"),
                    failure::toString);
            assertEquals(0,sent.get());
            assertNull(agent.getPendingEntryJson());
            verify(agents,never()).flushRevision(any());
            verify(gateway,never()).placeOrder(any(),any());
            assertDoesNotThrow(() -> com.example.quant.okxtrade.EntryObservation.requireCurrent("ANOTHER"));
        });
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"approved", "tier", "mark", "book", "all", "expired"})
    void threePublicReadsOverlapAfterFlatnessButApprovalStillNeedsEveryResult(String outcome) {
        var ready = new CountDownLatch(3);
        var done = new CountDownLatch(3);
        var flat = new java.util.concurrent.atomic.AtomicBoolean();
        var received = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(received);
        var window = new SingleSymbolEntryRisk.SignalWindow(received,received,received,received.minusSeconds(10),
                1,new BigDecimal("0.25"),clock::get);
        doAnswer(call -> {
            flat.set(true);
            return mapper.valueToTree(Map.of("code","0","data",List.of()));
        }).when(rest).privateGet(contains("/trade/orders-pending"));
        doAnswer(call -> {
            assertTrue(flat.get());
            assertTrue(AuthUserContext.requiresBoundOkxAccount());
            assertEquals("wallet",AuthUserContext.currentUsername().orElseThrow());
            assertEquals(java.time.Duration.ofSeconds(1),com.example.quant.crypto.EntryReadProbe.remaining());
            String path = call.getArgument(0);
            ready.countDown();
            assertTrue(ready.await(2,TimeUnit.SECONDS), "book, all tiers and mark are independent");
            try {
                if (outcome.equals("expired")) clock.set(received.plusMillis(1001));
                String route = path.contains("position-tiers") ? "tier" : path.contains("mark-price") ? "mark" : "book";
                if (outcome.equals("all") || outcome.equals(route))
                    throw new IllegalStateException("simulated failed "+outcome);
                if (path.contains("position-tiers")) return response(tier("0","50000","0.003","100"));
                if (path.contains("mark-price")) return response(Map.of("instId", SYMBOL,
                        "markPx", "80000", "ts", System.currentTimeMillis()));
                assertTrue(path.contains("/market/books"));
                return response(Map.of("bids",List.of(List.of("80000","1.3")), "ts", System.currentTimeMillis()));
            } finally {
                done.countDown();
            }
        }).when(rest).publicGet(anyString());
        acceptOrder();
        AuthUserContext.withBoundOkxAccount("wallet", () -> {
            if (outcome.equals("approved")) {
                assertEquals(0, new BigDecimal("1.3").compareTo(openWithWindow(window).quantity()));
            } else {
                var failure = assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () -> openWithWindow(window));
                String expected = switch (outcome) {
                    case "tier" -> "ENTRY_TIER_UNKNOWN";
                    case "mark" -> "ENTRY_MARK_UNKNOWN";
                    case "expired" -> "ENTRY_SIGNAL_STALE";
                    default -> "ENTRY_BOOK_UNKNOWN";
                };
                assertTrue(failure.getMessage().startsWith(expected), failure::getMessage);
                verifyNoInteractions(gateway);
            }
            return null;
        });
        assertEquals(0,done.getCount());
        verify(rest,times(3)).publicGet(anyString());
        assertNull(com.example.quant.crypto.EntryReadProbe.remaining());
    }

    @Test void concurrentTierSelectionUsesRoundedVolumeAndRefreshesAllEvidenceOnTheNextLeverage() {
        JsonNode tables = mapper.valueToTree(Map.of("code","0","data",List.of(
                tier("0","1.3","0.003","100"),tier("1.3","10000","0.010","50"))));
        doReturn(tables).when(rest).publicGet(contains("position-tiers"));
        doAnswer(call -> response(Map.of("bids", List.of(List.of("80000","1.39")), "ts",System.currentTimeMillis())))
                .when(rest).publicGet(contains("/market/books"));
        acceptOrder();
        var intent = AuthUserContext.withBoundOkxAccount("wallet", this::open).intent();
        assertEquals(0, new BigDecimal("1.3").compareTo(intent.size()));
        assertEquals(50,intent.leverage());
        verify(rest,times(2)).publicGet(contains("/market/books"));
        verify(rest,times(2)).publicGet(contains("position-tiers"));
        verify(rest,times(2)).publicGet(contains("mark-price"));
        verify(gateway, never()).setEntryLeverage(argThat(body -> "100".equals(body.get("lever"))), any());
        verify(gateway).setEntryLeverage(argThat(body -> "50".equals(body.get("lever"))), eq(intent.id()));
        verify(gateway).placeOrder(any(),any());
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void concurrentReviewCannotMaskAnEarlierDepthOrDeviationRejection(boolean drift) {
        var now = java.time.Instant.now();
        var window = new SingleSymbolEntryRisk.SignalWindow(now,now,now,now.minusSeconds(15),
                5,new BigDecimal("0.25"),() -> now);
        doAnswer(call -> response(Map.of("bids", List.of(List.of(drift?"81000":"80000","0.01")),
                "ts",System.currentTimeMillis()))).when(rest).publicGet(contains("/market/books"));
        doThrow(new IllegalStateException("injected")).when(rest).publicGet(contains("position-tiers"));
        doThrow(new IllegalStateException("injected")).when(rest).publicGet(contains("mark-price"));
        var failure = assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () ->
                AuthUserContext.withBoundOkxAccount("wallet",() -> openWithWindow(window)));
        assertTrue(failure.getMessage().startsWith(drift?"ENTRY_SIGNAL_DRIFT":"ENTRY_MIN_SIZE"),failure::getMessage);
        verifyNoInteractions(gateway);
        assertNull(agent.getPendingEntryJson());
    }

    @Test void finalRiskReadsUseRemainingTtlButLaterReconciliationIsNeverTimedOutByIt() {
        var received = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(received.plusMillis(700));
        var window = new SingleSymbolEntryRisk.SignalWindow(received,received,received,received.minusSeconds(10),
                1,new BigDecimal("0.25"),clock::get);
        doAnswer(call -> {
            assertEquals(java.time.Duration.ofMillis(300),com.example.quant.crypto.EntryReadProbe.remaining());
            clock.set(received.plusSeconds(5));
            return response(Map.of("ordId","10001","sCode","0"));
        }).when(gateway).placeOrder(any(),any());
        doAnswer(call -> {
            assertNull(com.example.quant.crypto.EntryReadProbe.remaining());
            Map<String,String> key = call.getArgument(0);
            return response(Map.of("instId",SYMBOL,"clOrdId",key.get("clOrdId"),"ordId","10001","state","filled",
                    "accFillSz","9.9","avgPx","80001"));
        }).when(gateway).queryOrder(any());
        var fill=AuthUserContext.withBoundOkxAccount("wallet",() -> openWithWindow(window));
        assertEquals(0,new BigDecimal("9.9").compareTo(fill.quantity()));
        verify(gateway).queryOrder(any());
        assertNull(com.example.quant.crypto.EntryReadProbe.remaining());
    }

    @Test
    void aNegativeItemCodeCannotConfirmLeverageEvenIfAllEchoedFieldsMatch() {
        doAnswer(call -> {
            Map<String,String> ack = new java.util.LinkedHashMap<>(call.<Map<String, String>>getArgument(0));
            ack.put("sCode", "51000");
            return response(ack);
        }).when(gateway).setEntryLeverage(any(), anyString());
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open)
                .getMessage().contains("ENTRY_LEVERAGE_UNCONFIRMED"));
        verify(gateway, never()).placeOrder(any(), any());
        verify(agents, never()).flushRevision(any());
    }

    @Test
    void boundOwnerReadsIndependentWalletAndPricePairsConcurrentlyAndStillChecksEveryGroup() {
        var wallet = new CountDownLatch(2);
        var prices = new CountDownLatch(2);
        doAnswer(call -> {
            checkReadPair(wallet);
            return response(Map.of("totalEq", "34000", "details", List.of(Map.of("ccy", "USDT", "availBal", "34000"))));
        }).when(rest).privateGet(contains("/balance"));
        doAnswer(call -> {
            checkReadPair(wallet);
            return response(Map.of("instId", SYMBOL, "maxBuy", "2", "maxSell", "9.99"));
        }).when(rest).privateGet(contains("/max-size"));
        doAnswer(call -> {
            checkReadPair(prices);
            return response(tier("0", "50000", "0.003", "100"));
        }).when(rest).publicGet(contains("position-tiers"));
        doAnswer(call -> {
            checkReadPair(prices);
            return response(Map.of("instId", SYMBOL, "markPx", "80000", "ts", System.currentTimeMillis()));
        }).when(rest).publicGet(contains("mark-price"));
        acceptOrder();
        var result = AuthUserContext.withBoundOkxAccount("wallet", this::open);
        assertEquals(new BigDecimal("9.9"), result.quantity());
        verify(rest, times(7)).privateGet(contains("/trade/orders-algo-pending?"));
        verify(rest).privateGet(contains("/account/positions?"));
        verify(rest).privateGet(contains("/trade/orders-pending?"));
        verify(gateway).placeOrder(any(), any());
        assertFalse(AuthUserContext.requiresBoundOkxAccount());
    }

    private static void checkReadPair(CountDownLatch pair) throws InterruptedException {
        assertTrue(AuthUserContext.requiresBoundOkxAccount());
        assertEquals("wallet", AuthUserContext.currentUsername().orElseThrow());
        pair.countDown();
        assertTrue(pair.await(2, TimeUnit.SECONDS), "independent requests should overlap on an idle pool");
    }

    @Test
    void receiptPrecedesLeverageAndOrderAndAllUseTheSameClientId() {
        acceptOrder();
        var intent = open().intent();
        var sequence = inOrder(gateway);
        sequence.verify(gateway).prepareEntry(eq(intent.id()), eq(SYMBOL), eq("SHORT"), eq(1L),
                argThat(facts -> facts.get("size").equals(intent.size()) && facts.containsKey("lossCap")));
        sequence.verify(gateway).setEntryLeverage(any(), eq(intent.id()));
        sequence.verify(gateway).placeOrder(argThat(body -> intent.id().equals(body.get("clOrdId"))), any());
    }

    @Test
    void missingCriticalReceiptLeavesNoExchangeSideEffectOrRetryIntent() {
        doThrow(new IllegalStateException("JOURNAL_COMMIT_FAILED")).when(gateway)
                .prepareEntry(anyString(), anyString(), anyString(), anyLong(), anyMap());
        var failure = assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::open);
        assertTrue(failure.getMessage().contains("JOURNAL_PREPARE_FAILED"));
        verify(gateway, never()).setEntryLeverage(any(), any());
        verify(gateway, never()).placeOrder(any(), any());
        verify(agents).findByUserNameOrderByUpdatedAtDesc("wallet");
        verifyNoMoreInteractions(agents);
        assertNull(agent.getPendingEntryJson());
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
        verify(gateway, never()).setEntryLeverage(any(), any());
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
        verify(gateway, never()).setEntryLeverage(argThat(body -> "100".equals(body.get("lever"))), any());
        verify(gateway).setEntryLeverage(argThat(body -> "50".equals(body.get("lever"))), eq(intent.id()));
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
        verify(gateway, never()).setEntryLeverage(argThat(body -> "100".equals(body.get("lever"))), any());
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
                .when(gateway).setEntryLeverage(any(), anyString());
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

    private SingleSymbolLiveEntry.Intent expiredMaker() {
        long quote = System.currentTimeMillis() - 11_000L;
        return new SingleSymbolLiveEntry.Intent("SS1", SYMBOL, "short", 10, BigDecimal.TEN,
                new BigDecimal("80000"), new BigDecimal("79000"), new BigDecimal("81000"), "program", "test",
                null, "{}", "DEMO", quote, quote, new BigDecimal("80002"));
    }

    @ParameterizedTest
    @CsvSource({"live,0,0", "partially_filled,2,3"})
    void recoveryCancelsAnExpiredMakerRemainderByOriginalIdAndReadsBackFinalQuantity(
            String state, String filled, String finalQuantity) throws Exception {
        agent.setPendingEntryJson(mapper.writeValueAsString(expiredMaker()));
        var key = Map.of("instId", SYMBOL, "clOrdId", "SS1");
        doReturn(response(Map.of("instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", state,
                        "accFillSz", filled, "avgPx", "80002")),
                response(Map.of("instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", "canceled",
                        "accFillSz", finalQuantity, "avgPx", "80002"))).when(gateway).queryOrder(key);
        doThrow(new IllegalStateException("cancel response lost")).when(gateway).cancelOrder(key);
        var hydrated = service.pending(agent);
        var fill = service.reconcile(hydrated);
        assertTrue(fill.terminal());
        assertEquals(new BigDecimal(finalQuantity), fill.quantity());
        var sequence = inOrder(gateway);
        sequence.verify(gateway).queryOrder(key);
        sequence.verify(gateway).cancelOrder(key);
        sequence.verify(gateway).queryOrder(key);
        verify(gateway, never()).placeOrder(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"11,80002", "1,0", "-1,80002"})
    void immediateMakerFillHasTheSameQuantityAndPriceChecksAsRestartedIntent(String filled, String price) {
        doReturn(response(Map.of("instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", "filled",
                "accFillSz", filled, "avgPx", price))).when(gateway).queryOrder(any());
        assertThrows(IllegalStateException.class, () -> service.reconcileMaker(expiredMaker()));
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void recoveryDoesNotCancelIfIdentityCannotBeProven() {
        doReturn(response(Map.of("instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", "live",
                "side", "buy", "accFillSz", "0"))).when(gateway).queryOrder(any());
        assertThrows(IllegalStateException.class, () -> service.reconcile(expiredMaker()));
        verify(gateway, never()).cancelOrder(any());
        verify(gateway, never()).placeOrder(any(), any());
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


    private SingleSymbolLiveEntry.Fill openWithWindow(SingleSymbolEntryRisk.SignalWindow window) {
        return service.open(agent, SYMBOL, "short", new BigDecimal("50000"), new BigDecimal("80000"),
                new BigDecimal("80320"), service.policyFor(agent, SYMBOL), null, "rule",
                new SingleSymbolAiAdvisor.Signal("RULE", null, null), rules, List.of(100, 50), false, window);
    }

    @Test void aNewBookCannotReviveAnExpiredSignalOrAnExcessiveMove() {
        var now = java.time.Instant.now();
        var expired = new SingleSymbolEntryRisk.SignalWindow(now.minusSeconds(3), now.minusSeconds(3),
                now.minusSeconds(3), now.minusSeconds(15), 2, new BigDecimal("0.25"), () -> now);
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () -> openWithWindow(expired))
                .getMessage().startsWith("ENTRY_SIGNAL_STALE"));
        var valid = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                5, new BigDecimal("0.25"), () -> now);
        when(rest.publicGet(contains("/market/books"))).thenReturn(response(Map.of(
                "asks", List.of(List.of("81001", "999")), "bids", List.of(List.of("81000", "999")),
                "ts", System.currentTimeMillis())));
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () -> openWithWindow(valid))
                .getMessage().startsWith("ENTRY_SIGNAL_DRIFT"));
        verifyNoInteractions(gateway);
        assertNull(agent.getPendingEntryJson());
    }

    @Test void signalExpiringDuringIntentCommitCannotReachTheExchangeOrLeaveAPhantomPendingOrder() {
        var now = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(now);
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                1, new BigDecimal("0.25"), clock::get);
        when(agents.flushRevision(agent)).thenAnswer(call -> {
            clock.set(now.plusMillis(1001));
            return 1L;
        });
        assertTrue(assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, () -> openWithWindow(window))
                .getMessage().startsWith("ENTRY_SIGNAL_STALE"));
        verify(gateway).setEntryLeverage(any(), anyString());
        verify(gateway, never()).placeOrder(any(), any());
        verify(agents, times(2)).flushRevision(agent);
        assertNull(agent.getPendingEntryJson());
    }

    @Test void eventReadFailureAfterCommitRejectsAnUnsentEntryWithoutStartingOrderRecovery() {
        var now = java.time.Instant.now();
        var committed = new java.util.concurrent.atomic.AtomicBoolean();
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                5, new BigDecimal("0.25"), () -> now, () -> {
                    if (committed.get()) throw new IllegalStateException("event source unavailable");
                    return true;
                });
        when(agents.flushRevision(agent)).thenAnswer(call -> { committed.set(true); return 1L; });
        var failure = assertThrows(SingleSymbolEntryRisk.SignalChanged.class, () -> openWithWindow(window));
        assertTrue(failure.getMessage().startsWith("ENTRY_SIGNAL_STALE"));
        verify(gateway, never()).placeOrder(any(), any());
        verify(gateway, never()).queryOrder(any());
        verify(agents, times(2)).flushRevision(agent);
        assertNull(agent.getPendingEntryJson());
    }

    @Test void aValidQuoteAtBothTimeAndPriceLimitsStillOpens() {
        var now = java.time.Instant.now();
        var window = new SingleSymbolEntryRisk.SignalWindow(now.minusSeconds(5), now.minusSeconds(5),
                now.minusSeconds(10), now.minusSeconds(59), 5, new BigDecimal("0.25"), () -> now);
        window.requireCurrent(new BigDecimal("80000"), new BigDecimal("80200"));
        acceptOrder();
        assertTrue(openWithWindow(window).quantity().signum() > 0);
        verify(gateway).placeOrder(any(), any());
    }


    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "expired", "paused", "replaced", "revised", "lateExpired", "latePaused", "lateDisconnected", "approved",
            "lateBookDrift", "lateBookDepth", "lateBookUncertain", "lateBookUnavailable"})
    void originalQuoteOrAgentAuthorizationCanExpireInsideTheRealGatewayEvenWithAFreshBookAndMark(String scenario) {
        var mode = com.example.quant.config.TradingMode.DEMO;
        var settings = new com.example.quant.config.TradingProperties(mode, true, 60, false);
        var real = new com.example.quant.okxtrade.OkxRestOrderGateway(rest, settings);
        var readiness = new com.example.quant.system.TradingReadinessService();
        readiness.update(com.example.quant.system.TradingEngineState.READY, "READY");
        var journal = com.example.quant.agent.journal.JournalFixture.create();
        var now = java.time.Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(now);
        var eventCurrent = new java.util.concurrent.atomic.AtomicBoolean(true);
        var bookChanged = scenario.startsWith("lateBook");
        var wireBook = new java.util.concurrent.atomic.AtomicReference<BookEvent>();
        if (bookChanged) {
            doReturn(response(Map.of("asks", List.of(List.of("80001", "999")),
                    "bids", List.of(List.of("80000", "999")), "ts", now.minusMillis(5).toEpochMilli())))
                    .when(rest).publicGet(contains("/market/books"));
        }
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now.minusSeconds(4), now,
                now.minusSeconds(15), 5, new BigDecimal("0.25"), clock::get, eventCurrent::get).watchBook(() -> {
            if (wireBook.get() != null && "lateBookUnavailable".equals(scenario))
                throw new IllegalStateException("offline");
            return wireBook.get();
        });
        var accounts = mock(com.example.quant.account.AccountSnapshotService.class);
        var positions = mock(com.example.quant.account.PositionSnapshotService.class);
        var ledger = mock(com.example.quant.ledger.LedgerPnlService.class);
        var day = mock(AccountDayRisk.class);
        var trades = mock(SingleSymbolTradeRecordRepository.class);
        var single = new com.example.quant.config.SingleSymbolProperties();
        single.setEnabled(true);
        single.setAllowedTradingMode(mode);
        var limits = new com.example.quant.config.ContractProperties(true, "fixture", 30, "SWAP", "USDT",
                null, null, null, null, 10, "isolated", null, new BigDecimal(".01"), new BigDecimal(".03"), null, false);
        var risk = new PreTradeRiskEngine(new com.example.quant.risk.AccountRiskGuardService(
                new com.example.quant.config.AccountRiskProperties(), null, null), accounts, positions,
                ledger, day, mock(com.example.quant.order.PendingOrderRepository.class), agents, trades,
                symbol -> rules, single, limits, new com.example.quant.config.AgentProperties(), mapper);
        org.springframework.test.util.ReflectionTestUtils.setField(real, "entryRisk", risk);
        org.springframework.test.util.ReflectionTestUtils.setField(real, "tradingReadinessService", readiness);
        org.springframework.test.util.ReflectionTestUtils.setField(real, "journal", journal);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setActiveSymbol(SYMBOL);
        agent.setMaxDailyLossPct(BigDecimal.valueOf(3));
        when(agents.findByUserNameOrderByUpdatedAtDesc("wallet")).thenReturn(List.of(agent));
        when(trades.settledAgentNet("wallet", 1L, "DEMO")).thenReturn(BigDecimal.ZERO);
        var latest = new TradingAgentEntity();
        latest.setId(1L);
        latest.setUserName("wallet");
        latest.setRevision(8L);
        latest.setStatus(TradingAgentStatus.PAUSED);
        when(agents.flushRevision(agent)).thenReturn(7L);
        boolean afterGateway = scenario.startsWith("late") || "approved".equals(scenario);
        boolean expired = "expired".equals(scenario) || "lateExpired".equals(scenario) || "lateDisconnected".equals(scenario);
        var inTransport = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(agents.fixedApprovalRevision(1L,"wallet",SYMBOL)).thenReturn(java.util.Optional.of(agent.getRevision()));
        when(agents.fixedExecutionRevision(1L, "wallet")).thenAnswer(call -> switch (scenario) {
            case "expired", "lateExpired", "lateDisconnected", "approved", "lateBookDrift", "lateBookDepth",
                    "lateBookUncertain", "lateBookUnavailable" -> java.util.Optional.of(7L);
            case "latePaused" -> inTransport.get() ? java.util.Optional.empty() : java.util.Optional.of(7L);
            case "revised" -> java.util.Optional.of(8L);
            default -> java.util.Optional.empty();
        });
        when(agents.findByIdAndUserName(1L, "wallet")).thenReturn(java.util.Optional.of(latest));
        when(accounts.verifiedFunds()).thenAnswer(call -> {
            latest.setPendingEntryJson("replaced".equals(scenario) ? "NEW_INTENT" : agent.getPendingEntryJson());
            if ("expired".equals(scenario)) clock.set(now.plusSeconds(2));
            var equity = new BigDecimal("34000");
            return new AccountSnapshotService.VerifiedFunds(equity, equity, equity);
        });
        when(ledger.summary("wallet")).thenReturn(new com.example.quant.ledger.LedgerPnlService.Summary(
                null, null, null, null, BigDecimal.ZERO, "EXCHANGE_RECENT_LEDGER"));
        when(day.read(eq("wallet"), eq("DEMO"), any(), nullable(String.class)))
                .thenReturn(new AccountDayRisk.Snapshot(BigDecimal.ZERO, Map.of()));
        when(rest.privateGet(contains("max-size"))).thenReturn(response(Map.of("instId", SYMBOL, "maxSell", "2")));
        when(rest.privatePost(eq("/api/v5/account/set-leverage"), anyMap(), any(Runnable.class)))
                .thenAnswer(call -> {
                    call.<Runnable>getArgument(2).run();
                    return response(call.<Map<String,String>>getArgument(1));
                });
        when(rest.privatePost(eq("/api/v5/trade/order"), any(Object.class), any(Runnable.class))).thenAnswer(call -> {
            inTransport.set(true);
            if ("lateExpired".equals(scenario)) clock.set(now.plusSeconds(2));
            if ("lateDisconnected".equals(scenario)) eventCurrent.set(false);
            if (bookChanged) {
                var best = new BookLevel(new BigDecimal("lateBookDrift".equals(scenario) ? "79000" : "80000"),
                        new BigDecimal("0.1"));
                var bids = "lateBookDepth".equals(scenario)
                        ? List.of(best, new BookLevel(new BigDecimal("78000"), BigDecimal.TEN)) : List.of(best);
                wireBook.set(new BookEvent(SYMBOL, bids, List.of(new BookLevel(new BigDecimal("80001"),
                        BigDecimal.TEN)), null, now, now));
            }
            call.<Runnable>getArgument(2).run();
            Map<String, Object> order = call.getArgument(1);
            submissions.add(order);
            return response(Map.of("instId", SYMBOL, "ordId", "10001", "sCode", "0", "clOrdId", order.get("clOrdId")));
        });
        when(rest.privateGet(startsWith("/api/v5/trade/order?"))).thenAnswer(call -> response(Map.of(
                "instId", SYMBOL, "clOrdId", submissions.get(0).get("clOrdId"), "ordId", "10001",
                "state", "filled", "accFillSz", submissions.get(0).get("sz"), "avgPx", "80000")));
        var live = new SingleSymbolLiveEntry(rest, real, () -> OkxPositionMode.NET, agents, mapper);
        com.example.quant.auth.AuthUserContext.runAs("wallet", () -> {
            org.junit.jupiter.api.function.Executable open = () ->
                    live.open(agent, SYMBOL, "short", new BigDecimal("50000"), new BigDecimal("80000"),
                            new BigDecimal("80320"), live.policyFor(agent, SYMBOL), null, "rule",
                            new SingleSymbolAiAdvisor.Signal("RULE", null, null), rules, List.of(10), false, window);
            if ("approved".equals(scenario)) {
                assertDoesNotThrow(open);
            } else if (bookChanged) {
                String reason = switch (scenario) {
                    case "lateBookDrift" -> "ENTRY_SIGNAL_DRIFT";
                    case "lateBookDepth" -> "ENTRY_BOOK_DEPTH_CHANGED";
                    default -> "ENTRY_BOOK_UNCONFIRMED";
                };
                assertTrue(assertThrows(SingleSymbolEntryRisk.SignalChanged.class, open)
                        .getMessage().startsWith(reason));
                verify(rest, times(1)).publicGet(contains("/market/books"));
            } else if (expired) {
                assertTrue(assertThrows(SingleSymbolEntryRisk.SignalChanged.class, open)
                        .getMessage().contains("ENTRY_SIGNAL_STALE"));
            } else {
                assertTrue(assertThrows(com.example.quant.okxtrade.OrderNotSubmittedException.class, open)
                        .getMessage().contains("AUTHORIZATION_CHANGED"));
            }
            // ACK is intentionally asynchronous. Drain the fixture queue before inspecting its history.
            var receipts = (java.util.concurrent.ThreadPoolExecutor)
                    org.springframework.test.util.ReflectionTestUtils.getField(journal, "receipts");
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "shutdown");
            assertTrue(assertDoesNotThrow(() -> receipts.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)));
            org.assertj.core.api.Assertions.assertThat(journal.timeline(null, 10))
                    .extracting(com.example.quant.agent.journal.DecisionJournal.Event::stage)
                    .containsExactly("approved".equals(scenario) ? "ACK" : "REJECTED",
                            "AUTHORIZED", "LEVERAGE", "PREPARED");
        });
        verify(agents).fixedApprovalRevision(1L,"wallet",SYMBOL);
        verify(accounts).verifiedFunds();
        verify(accounts, never()).verifiedEquity();
        verify(rest).privatePost(eq("/api/v5/account/set-leverage"), anyMap(), any(Runnable.class));
        verify(rest, never()).privatePost(eq("/api/v5/trade/order"), any(Object.class));
        verify(rest, times(afterGateway ? 1 : 0))
                .privatePost(eq("/api/v5/trade/order"), any(Object.class), any(Runnable.class));
        verify(rest, times("approved".equals(scenario) ? 1 : 0)).privateGet(startsWith("/api/v5/trade/order?"));
        verify(agents, times(afterGateway ? 2 : 1)).fixedExecutionRevision(1L, "wallet");
        assertEquals("approved".equals(scenario) ? 1 : 0, submissions.size());
        if ("approved".equals(scenario)) {
            verify(agents).flushRevision(agent);
            assertEquals(live.pending(agent).id(), submissions.get(0).get("clOrdId"));
        } else if (expired || bookChanged) {
            verify(agents, times(2)).flushRevision(agent);
            assertNull(agent.getPendingEntryJson());
        } else {
            verify(agents, times(1)).flushRevision(agent);
            assertEquals(TradingAgentStatus.PAUSED, latest.getStatus());
            if ("replaced".equals(scenario)) {
                verify(agents, never()).flushRevision(latest);
                assertEquals("NEW_INTENT", latest.getPendingEntryJson());
            } else {
                verify(agents).flushRevision(latest);
                assertNull(latest.getPendingEntryJson());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"long,100.49,100.51,true", "long,99.49,99.51,false",
            "short,99.49,99.51,true", "short,100.49,100.51,false",
            "long,100.504,100.53,true", "short,99.47,99.496,true"})
    void makerDeviationUsesTheNormalizedPassiveOrderPrice(String side, String bid, String ask, boolean allowed) {
        var tickRules = new OkxInstrumentRules(SYMBOL, BigDecimal.ONE, "BTC",
                new BigDecimal(".01"), new BigDecimal(".01"), new BigDecimal(".01"), 100);
        when(rest.publicGet(contains("/market/books"))).thenAnswer(call -> response(Map.of(
                "asks", List.of(List.of(ask, "999")), "bids", List.of(List.of(bid, "999")),
                "ts", System.currentTimeMillis())));
        when(rest.publicGet(contains("mark-price"))).thenAnswer(call -> response(Map.of(
                "instId", SYMBOL, "markPx", "100", "ts", System.currentTimeMillis())));
        var now = java.time.Instant.now();
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                5, new BigDecimal(".50"), () -> now);
        acceptOrder();
        java.util.function.Supplier<SingleSymbolLiveEntry.Fill> open = () -> service.open(agent, SYMBOL, side,
                new BigDecimal("500"), new BigDecimal("100"), null,
                service.policyFor(agent, SYMBOL).withRiskPct(new BigDecimal("1.5")), null, "rule",
                new SingleSymbolAiAdvisor.Signal("RULE", null, null), tickRules, List.of(5), true, window);
        if (allowed) {
            var fill = open.get();
            assertEquals(1, submissions.size());
            var price = tickRules.normalizePrice(new BigDecimal("long".equals(side) ? bid : ask));
            assertEquals(price.toPlainString(), submissions.get(0).get("px"));
            assertEquals(price, fill.intent().makerPrice());
        } else {
            assertTrue(assertThrows(SingleSymbolEntryRisk.SignalChanged.class, open::get)
                    .getMessage().startsWith("ENTRY_SIGNAL_DRIFT"));
            verifyNoInteractions(gateway);
        }
    }

    @Test void pausedDuringGatewayPreparationCannotStrandAnUnsentIntentOrOverwriteThePause() {
        var current = new TradingAgentEntity();
        current.setId(1L);
        current.setUserName("wallet");
        current.setStatus(TradingAgentStatus.PAUSED);
        current.setRevision(8L);
        when(agents.flushRevision(agent)).thenReturn(7L)
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("concurrent pause"));
        when(agents.findByIdAndUserName(1L, "wallet")).thenReturn(java.util.Optional.of(current));
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            current.setPendingEntryJson(agent.getPendingEntryJson());
            assertNotNull(current.getPendingEntryJson());
            throw new com.example.quant.okxtrade.OrderNotSubmittedException("SINGLE_SYMBOL_ENTRY_DISABLED", null);
        });
        assertThrows(com.example.quant.okxtrade.OrderNotSubmittedException.class, this::open);
        assertNull(current.getPendingEntryJson());
        assertEquals(TradingAgentStatus.PAUSED, current.getStatus());
        verify(agents).flushRevision(current);
        verify(gateway, never()).queryOrder(any());
    }


    @ParameterizedTest
    @CsvSource({
            "long,100,102,101,98.50,102.25,100,4.88",
            "short,98,100,99,101.50,97.75,100,4.88",
            "long,100,102,101,98.50,102.25,50000,209.87",
            "short,98,100,99,101.50,97.75,50000,209.87",
            "long,100.004,102,101,98.50,102.25,100,4.88",
            "short,98,99.996,99,101.50,97.75,100,4.88"
    })
    void makerRiskAndAttachedStopUseTheActualPassivePrice(String side, String bid, String ask, String mark,
            BigDecimal stop, BigDecimal target, BigDecimal budget, BigDecimal quantity) {
        var tickRules = new OkxInstrumentRules(SYMBOL, BigDecimal.ONE, "BTC",
                new BigDecimal(".01"), new BigDecimal(".01"), new BigDecimal(".01"), 100);
        when(rest.publicGet(contains("/market/books"))).thenAnswer(call -> response(Map.of(
                "asks", List.of(List.of(ask, "999")), "bids", List.of(List.of(bid, "999")),
                "ts", System.currentTimeMillis())));
        when(rest.publicGet(contains("mark-price"))).thenAnswer(call -> response(Map.of(
                "instId", SYMBOL, "markPx", mark, "ts", System.currentTimeMillis())));
        when(rest.privateGet(contains("max-size"))).thenReturn(response(Map.of(
                "instId", SYMBOL, "maxBuy", "999", "maxSell", "999")));
        var reference = new BigDecimal("100");
        var now = java.time.Instant.now();
        var window = new SingleSymbolEntryRisk.SignalWindow(now, now, now, now.minusSeconds(15),
                5, new BigDecimal(".50"), () -> now);
        acceptOrder();
        doAnswer(call -> {
            var submitted = submissions.get(0);
            return response(Map.of("instId", SYMBOL, "clOrdId", submitted.get("clOrdId"),
                    "ordId", "10001", "state", "filled", "accFillSz", submitted.get("sz"),
                    "avgPx", submitted.get("px")));
        }).when(gateway).queryOrder(any());
        var policy = service.policyFor(agent, SYMBOL).withRiskPct(new BigDecimal("1.5"));
        var fill = service.open(agent, SYMBOL, side, budget, reference, null, policy, null, "rule",
                new SingleSymbolAiAdvisor.Signal("RULE", null, null), tickRules, List.of(5), true, window);
        var intent = service.pending(agent);
        var order = mapper.valueToTree(submissions.get(0));
        var attached = order.path("attachAlgoOrds").path(0);
        // Margin permits floor(100 * .98 * 5 / 1.0025 / 100) = 4.88 contracts.
        // With ample margin, 1% of 34000 / (1.50 stop + .12 round trip) permits 209.87.
        assertAll(
                () -> assertEquals(1, submissions.size()),
                () -> assertEquals("post_only", order.path("ordType").asText()),
                () -> assertEquals("long".equals(side) ? "buy" : "sell", order.path("side").asText()),
                () -> assertEquals(intent.id(), order.path("clOrdId").asText()),
                () -> assertEquals(0, reference.compareTo(new BigDecimal(order.path("px").asText()))),
                () -> assertEquals(0, reference.compareTo(intent.price())),
                () -> assertEquals(0, reference.compareTo(intent.makerPrice())),
                () -> assertEquals(0, reference.compareTo(fill.price())),
                () -> assertEquals(0, stop.compareTo(new BigDecimal(attached.path("slTriggerPx").asText()))),
                () -> assertEquals("mark", attached.path("slTriggerPxType").asText()),
                () -> assertEquals("-1", attached.path("slOrdPx").asText()),
                () -> assertEquals(0, stop.compareTo(intent.sl())),
                () -> assertEquals(0, target.compareTo(intent.tp())),
                () -> assertEquals(0, quantity.compareTo(new BigDecimal(order.path("sz").asText()))),
                () -> assertEquals(0, quantity.compareTo(fill.quantity())),
                () -> assertEquals(0, quantity.compareTo(intent.size())),
                () -> assertEquals(0, policy.rPct().compareTo(ExitPolicy.fromJson(intent.exitPolicyJson()).rPct())));
        verify(gateway).prepareEntry(eq(intent.id()), eq(SYMBOL), eq(side.toUpperCase(java.util.Locale.ROOT)),
                eq(agent.getId()), argThat(facts -> reference.compareTo((BigDecimal) facts.get("price")) == 0
                        && reference.compareTo((BigDecimal) facts.get("orderPrice")) == 0
                        && stop.compareTo((BigDecimal) facts.get("stop")) == 0
                        && target.compareTo((BigDecimal) facts.get("target")) == 0
                        && quantity.compareTo((BigDecimal) facts.get("size")) == 0
                        && new BigDecimal("209.87").compareTo((BigDecimal) facts.get("lossCap")) == 0));
    }
}

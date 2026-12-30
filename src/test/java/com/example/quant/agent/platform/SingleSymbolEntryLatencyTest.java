package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionSpan;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.TimingStore;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SingleSymbolEntryLatencyTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Map<String, String> KEY = Map.of("instId", SYMBOL, "clOrdId", "SS1");
    private final ObjectMapper mapper = new ObjectMapper();
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final SingleSymbolLiveEntry service = new SingleSymbolLiveEntry(rest, gateway,
            () -> OkxPositionMode.NET, mock(TradingAgentRepository.class), mapper);

    private SingleSymbolLiveEntry.Intent maker(long observedAt) {
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        return new SingleSymbolLiveEntry.Intent("SS1", SYMBOL, "short", 10, BigDecimal.TEN,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.valueOf(11), "program", "test",
                null, "{}", "DEMO", observedAt, observedAt, BigDecimal.TEN);
    }

    private JsonNode order(String state, String size) {
        return mapper.valueToTree(Map.of("code", "0", "data", List.of(Map.of(
                "instId", SYMBOL, "clOrdId", "SS1", "ordId", "10", "state", state,
                "accFillSz", size, "avgPx", "10", "side", "sell", "posSide", "net"))));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void flatCheckMeasuresAllAlgoBatchesOnceIncludingCallerAndFailure(boolean reject) {
        var pulse = new ExecutionPulse();
        var config = new TradingProperties(TradingMode.DEMO, true, 60, false);
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        var first = new CountDownLatch(4);
        var callers = ConcurrentHashMap.<Thread>newKeySet();
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            if (path.contains("orders-algo-pending")) {
                callers.add(Thread.currentThread());
                first.countDown();
                assertTrue(first.await(3, TimeUnit.SECONDS));
                long start = System.nanoTime();
                Thread.sleep(15);
                ExecutionSpan.stage("api", System.nanoTime() - start);
                if (reject && path.contains("ordType=trigger&")) throw new IllegalStateException("injected");
            }
            return empty;
        });
        try (var telemetry = new ExecutionTelemetry(pulse, config, mock(TimingStore.class))) {
            try (var ignored = ExecutionSpan.enter(pulse, "alice", 1L, SYMBOL, "TIMER")) {
                ExecutionSpan.riskStart();
                if (reject) assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::checkFlat);
                else checkFlat();
                ExecutionSpan.riskEnd();
            }
            assertTrue(callers.contains(Thread.currentThread()));
            assertTrue(callers.size() >= 4);
            var times = telemetry.snapshot("alice", null).phases();
            assertTrue(times.containsKey("risk_algo_wall"), times.keySet().toString());
            double wall = times.get("risk_algo_wall").mean();
            double batches = 0;
            for (int i = 1; i <= (reject ? 1 : 2); i++) {
                var phase = times.get("risk_algo_" + i);
                assertEquals(1, phase.count());
                batches += phase.mean();
            }
            assertEquals(!reject, times.containsKey("risk_algo_2"));
            assertFalse(times.containsKey("risk_algo_3"));
            assertTrue(batches <= wall);
            assertTrue(times.get("api").mean() >= (reject ? 15 : 30));
            assertTrue(times.get("api").mean() <= wall);
            assertEquals(times.get("risk_total").mean(),
                    times.get("risk_local").mean() + times.get("api").mean(), 0.00001);
        }
    }

    @Test void liveMakerYieldsAfterOneReadAndResumesByPersistedId() throws Exception {
        var intent = maker(System.currentTimeMillis());
        var agent = new TradingAgentEntity();
        agent.setPendingEntryJson(mapper.writeValueAsString(intent));
        when(gateway.queryOrder(KEY)).thenReturn(order("live", "0"), order("filled", "10"));
        long beforeRead = System.currentTimeMillis();
        var pending = assertThrows(SingleSymbolLiveEntry.MakerPending.class, () -> service.reconcileMaker(intent));
        assertSame(intent, pending.intent());
        assertTrue(pending.nextCheckAtMillis() >= beforeRead + 1_000L);
        assertTrue(pending.nextCheckAtMillis() <= System.currentTimeMillis() + 1_000L);
        verify(gateway).queryOrder(KEY);
        var finalFill = service.reconcile(service.pending(agent));
        assertTrue(finalFill.terminal());
        assertEquals(BigDecimal.TEN, finalFill.quantity());
        verify(gateway, times(2)).queryOrder(KEY);
        verifyNoMoreInteractions(gateway);
    }

    @Test void resumedMakerDoesNotSlideItsDeadlineOrPlaceAnotherOrder() {
        var intent = maker(System.currentTimeMillis() - 9_100L);
        when(gateway.queryOrder(KEY)).thenReturn(order("live", "0"));
        var waiting = assertThrows(SingleSymbolLiveEntry.MakerPending.class, () -> service.reconcile(intent));
        assertEquals(intent.bookTime() + 10_000, waiting.nextCheckAtMillis());
        verify(gateway).queryOrder(KEY);
        verifyNoMoreInteractions(gateway);
    }

    @Test void anUnknownOrderStatusIsNotTreatedAsAConfirmedLiveMaker() {
        var intent = maker(System.currentTimeMillis());
        when(gateway.queryOrder(KEY)).thenReturn(order("unknown", "0"));
        var failure = assertThrows(IllegalStateException.class, () -> service.reconcileMaker(intent));
        assertFalse(failure instanceof SingleSymbolLiveEntry.MakerPending);
        verify(gateway).queryOrder(KEY);
        verifyNoMoreInteractions(gateway);
    }

    @Test void makerExposesPartialQuantityForProtectionWithoutWaitingForTheRemainder() {
        var intent = maker(System.currentTimeMillis());
        when(gateway.queryOrder(KEY)).thenReturn(order("partially_filled", "2"), order("filled", "10"));
        var partial = service.reconcileMaker(intent);
        assertFalse(partial.terminal());
        assertEquals(BigDecimal.valueOf(2), partial.quantity());
        verify(gateway).queryOrder(KEY);
        verifyNoMoreInteractions(gateway);
    }

    @Test void onlyIndependentAlgoGroupsOverlapAndEveryReadUsesTheStrictOwner() {
        var overlap = new CountDownLatch(2);
        var active = new AtomicInteger();
        var seen = ConcurrentHashMap.<String>newKeySet();
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            assertTrue(AuthUserContext.requiresBoundOkxAccount());
            assertEquals("alice", AuthUserContext.currentUsername().orElseThrow());
            String path = call.getArgument(0);
            if (path.contains("/orders-algo-pending?")) {
                assertTrue(seen.add(path.split("ordType=")[1].split("&")[0]));
                assertTrue(active.incrementAndGet() <= 4);
                try {
                    overlap.countDown();
                    assertTrue(overlap.await(2, TimeUnit.SECONDS), "independent reads remained serial");
                } finally {
                    active.decrementAndGet();
                }
            } else {
                assertEquals(0, active.get());
                assertEquals(7, seen.size());
            }
            return empty;
        });
        checkFlat();
        assertEquals(Set.of("conditional%2Coco", "trigger", "move_order_stop", "chase",
                "iceberg", "twap", "smart_iceberg"), seen);
        var order = inOrder(rest);
        order.verify(rest).privateGet(contains("/account/positions?"));
        order.verify(rest).privateGet(contains("/trade/orders-pending?"));
        assertTrue(AuthUserContext.currentUsername().isEmpty());
        assertFalse(AuthUserContext.requiresBoundOkxAccount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"conditional%2Coco", "trigger", "move_order_stop", "chase", "iceberg", "twap", "smart_iceberg"})
    void anUnavailableGroupAlwaysRejectsBeforeCheckingFlatness(String failed) {
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            if (path.contains("ordType=" + failed + "&")) throw new IllegalStateException("unavailable");
            return empty;
        });
        var rejection = assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::checkFlat);
        assertTrue(rejection.getMessage().contains("ENTRY_ALGO_UNKNOWN"));
        verify(rest, never()).privateGet(contains("/account/positions?"));
        verify(rest, never()).privateGet(contains("/trade/orders-pending?"));
    }

    @Test void aLaterAlgoPageStillPrecedesPositionsAndCanVetoTheEntry() {
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        var result = mapper.createObjectNode().put("code", "0");
        var page = result.putArray("data");
        for (int i = 1; i <= 100; i++) page.addObject().put("algoId", i).put("ordType", "trigger")
                .put("instId", SYMBOL).put("instType", "SWAP").put("side", "sell")
                .put("posSide", "net").put("reduceOnly", "true");
        var veto = mapper.valueToTree(Map.of("code", "0", "data", List.of(Map.of(
                "instId", SYMBOL, "instType", "SWAP", "ordType", "trigger",
                "side", "sell", "posSide", "net", "reduceOnly", "false"))));
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            assertEquals("alice", AuthUserContext.currentUsername().orElseThrow());
            assertTrue(AuthUserContext.requiresBoundOkxAccount());
            String path = call.getArgument(0);
            if (path.endsWith("ordType=trigger&limit=100")) return result;
            if (path.endsWith("ordType=trigger&limit=100&after=100")) return veto;
            return empty;
        });
        var rejection = assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::checkFlat);
        assertTrue(rejection.getMessage().contains("ENTRY_PENDING_ALGO"));
        var ordering = inOrder(rest);
        ordering.verify(rest).privateGet(endsWith("ordType=trigger&limit=100"));
        ordering.verify(rest).privateGet(endsWith("ordType=trigger&limit=100&after=100"));
        verify(rest, never()).privateGet(contains("/account/positions?"));
    }

    @Test void rejectionDrainsTheOtherBoundReadsBeforeReturningTheAccountLock() throws Exception {
        var otherStarted = new CountDownLatch(1);
        var rejected = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            if (path.contains("ordType=trigger&")) {
                otherStarted.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } else if (path.contains("ordType=conditional%2Coco&")) {
                assertTrue(otherStarted.await(5, TimeUnit.SECONDS));
                rejected.countDown();
                throw new IllegalStateException("unavailable");
            }
            return empty;
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var check = executor.submit(() -> assertThrows(SingleSymbolLiveEntry.EntryRiskException.class, this::checkFlat));
            assertTrue(rejected.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> check.get(100, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(check.get(5, TimeUnit.SECONDS).getMessage().contains("ENTRY_ALGO_UNKNOWN"));
            verify(rest, never()).privateGet(contains("/account/positions?"));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test void simultaneousBindingsRetainExactOwnerAndNeverUseEachOthersPrivateReads() throws Exception {
        var firstRead = new CountDownLatch(2);
        var owners = ConcurrentHashMap.<String>newKeySet();
        var empty = mapper.valueToTree(Map.of("code", "0", "data", List.of()));
        when(rest.privateGet(anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            String owner = path.contains("instId=" + SYMBOL) ? "alice" : "Alice";
            assertEquals(owner, AuthUserContext.currentUsername().orElseThrow());
            assertTrue(AuthUserContext.requiresBoundOkxAccount());
            if (owners.add(owner)) {
                firstRead.countDown();
                assertTrue(firstRead.await(5, TimeUnit.SECONDS));
            }
            return empty;
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(this::checkFlat);
            var second = executor.submit(() -> AuthUserContext.withBoundOkxAccount("Alice", () -> {
                SingleSymbolEntryRisk.requireFlat(rest, "ETH-USDT-SWAP", OkxPositionMode.NET);
                return null;
            }));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            verify(rest, times(9)).privateGet(contains("instId=" + SYMBOL));
            verify(rest, times(9)).privateGet(contains("instId=ETH-USDT-SWAP"));
        } finally {
            executor.shutdownNow();
        }
    }

    private void checkFlat() {
        AuthUserContext.withBoundOkxAccount("alice", () -> {
            SingleSymbolEntryRisk.requireFlat(rest, SYMBOL, OkxPositionMode.NET);
            return null;
        });
    }
}

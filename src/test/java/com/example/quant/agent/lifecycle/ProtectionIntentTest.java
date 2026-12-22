package com.example.quant.agent.lifecycle;

import com.example.quant.account.PositionCloseService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.agent.budget.AutoTradeBudgetService;
import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxTradeAdapter;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderService;
import com.example.quant.tradeplan.TradePlanType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.example.quant.agent.lifecycle.AutoTradeLifecycleServiceTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:protection_claim;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProtectionIntentTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final String OWNER = "protection-test-owner";
    private static final Instant T = Instant.parse("2026-06-18T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired TradeOrderRepository rows;
    @Autowired PlatformTransactionManager transactions;
    private final AgentProperties properties = new AgentProperties();
    private final PositionSnapshotService positions = mock(PositionSnapshotService.class);
    private final FakeExchange exchange = new FakeExchange();
    private PendingOrder order;

    @BeforeEach void prepare() {
        order = autoOrder(new PendingOrderService(120), new AutoTradeBudgetService(properties),
                samplePlan(SYMBOL, TradePlanType.OPEN_LONG));
        order.markSubmitted(T, "entry-ord-1");
        when(positions.positions()).thenReturn(List.of(position(SYMBOL, "long", "10", "100", "5", "1000")));
    }

    private AutoTradeLifecycleService lifecycle() {
        return lifecycle(rows);
    }

    private AutoTradeLifecycleService lifecycle(TradeOrderRepository repository) {
        var pending = mock(PendingOrderService.class);
        when(pending.allOrders()).thenReturn(List.of(order));
        var service = new AutoTradeLifecycleService(pending, mock(AutoTradeBudgetService.class), properties,
                exchange, positions, null, repository);
        service.configureExchangeMode(new TradingProperties(TradingMode.DEMO, false, 120, false));
        service.configureProtectionTransactions(transactions);
        return service;
    }

    private void run() {
        var service = lifecycle();
        AuthUserContext.runAs(OWNER, () -> service.runOnce(T.plusSeconds(30)));
    }

    private List<TradeOrderEntity> intents() {
        return rows.findByUserNameAndPendingOrderIdOrderByCreatedAtAsc(OWNER, order.id().toString());
    }

    @ParameterizedTest
    @ValueSource(strings={"live-price","live-size","cancel-lost","missing-actual","invalid-actual","ambiguous"})
    void generalOrderSyncCannotRewritePendingProtectionFacts(String problem) {
        exchange.writeIssue="lost";
        run();
        var sent=exchange.submitted.get(0);
        String id=sent.get("algoClOrdId");
        var live=exchange.liveRow(sent);
        if (problem.startsWith("live")) {
            exchange.pending.put(id,live.put(problem.equals("live-size")?"sz":"slTriggerPx","1"));
        } else if ("cancel-lost".equals(problem)) {
            var record=intents().get(0);
            record.setOkxState(ProtectionIntents.CANCELING);
            rows.saveAndFlush(record);
            exchange.pending.put(id,live);
        } else {
            live.put("state","canceled");
            if ("missing-actual".equals(problem)) live.remove("actualSz");
            if ("invalid-actual".equals(problem)) live.put("actualSz","?");
            exchange.detail.put(id,live);
            exchange.duplicateDetail="ambiguous".equals(problem);
        }
        var current=new com.example.quant.okxtrade.OkxCurrentOrderService(exchange);
        var sync=new com.example.quant.okxtrade.OkxCurrentOrderSyncService(current,rows,transactions);
        org.springframework.test.util.ReflectionTestUtils.setField(sync,"tradingMode",com.example.quant.config.TradingMode.DEMO);
        AuthUserContext.runAs(OWNER,sync::syncOnce);
        assertThat(exchange.externalTransactions).containsOnly(false);
        assertThat(intents()).singleElement().satisfies(r -> {
            assertThat(r.getOkxState()).isEqualTo(problem.equals("cancel-lost")?ProtectionIntents.CANCELING:ProtectionIntents.SENDING);
            assertThat(r.getStatus()).isEqualTo("RECONCILING");
            assertThat(r.getSize()).isEqualByComparingTo(sent.get("sz"));
            assertThat(r.getPrice()).isEqualByComparingTo(sent.get("slTriggerPx"));
        });
        exchange.writeIssue="";
        run();
        assertThat(exchange.submitted).hasSize(1);
    }

    @Test void eachStandaloneLegHasCommittedIdentityBeforePostAndIsConfirmedFromTheLiveBook() {
        run();
        assertThat(exchange.submitted).hasSize(4);
        assertThat(exchange.committed).containsExactly(true, true, true, true);
        assertThat(exchange.externalTransactions).containsOnly(false);
        assertThat(intents()).hasSize(4).allSatisfy(row -> {
            assertThat(row.getExchangeMode()).isEqualTo("DEMO");
            assertThat(row.getStatus()).isEqualTo("PROTECTION_SUBMITTED");
            assertThat(row.getClOrdId()).matches("[A-Za-z0-9]{1,32}");
            assertThat(row.getOkxOrdId()).isEqualTo("a" + row.getClOrdId());
            assertThat(row.isReduceOnly()).isTrue();
        });
        run();
        assertThat(exchange.submitted).hasSize(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "missing-code", "wrong-code", "invalid-shape", "malformed-row", "truncated",
            "foreign-only", "duplicate-row"})
    void incompletePendingBookIsNeverAbsence(String issue) {
        exchange.pendingIssue = issue;
        run();
        run();
        assertThat(exchange.submitted).isEmpty();
        assertThat(exchange.canceled).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lost", "duplicate", "null", "partial", "wrong-id", "wrong-quantity", "wrong-trigger",
            "missing-sl-execution", "wrong-sl-execution"})
    void uncertainOrConflictingReadbackCannotBeResubmittedAcrossRestart(String issue) {
        exchange.writeIssue = issue;
        run();
        run();
        assertThat(exchange.submitted).hasSize(1);
        assertThat(exchange.lookups).contains(exchange.submitted.get(0).get("algoClOrdId"));
        assertThat(intents()).hasSize(1);
        assertThat(intents().get(0).getStatus()).isEqualTo("RECONCILING");
        assertThat(order.status()).isNotEqualTo(OrderStatus.PROTECTION_SUBMITTED);
    }

    @Test void simulatedProcessDeathAfterPostStillReconcilesFromTheCommittedClientId() {
        exchange.writeIssue = "crash";
        assertThatThrownBy(this::run).isInstanceOf(SimulatedProcessDeath.class);
        assertThat(intents()).singleElement().extracting(TradeOrderEntity::getStatus).isEqualTo("RECONCILING");
        String key = exchange.submitted.get(0).get("algoClOrdId");
        exchange.writeIssue = "";
        run();
        assertThat(exchange.submitted).hasSize(1);
        assertThat(exchange.lookups).contains(key);
        exchange.detail.put(key, exchange.liveRow(exchange.submitted.get(0)));
        run();
        assertThat(exchange.submitted).hasSize(4);
        assertThat(exchange.submitted.stream().filter(p -> p.containsKey("slTriggerPx"))).hasSize(1);
        assertThat(intents()).allMatch(r -> "PROTECTION_SUBMITTED".equals(r.getStatus()));
    }

    @Test void concurrentInstancesCannotBothSendWhileOneAwaitsAcknowledgement() throws Exception {
        exchange.writeIssue = "block";
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(this::run);
            assertThat(exchange.entered.await(5, TimeUnit.SECONDS)).isTrue();
            run();
            assertThat(exchange.submitted).hasSize(1);
            assertThat(intents()).hasSize(1);
            exchange.release.countDown();
            first.get(5, TimeUnit.SECONDS);
            assertThat(exchange.submitted).hasSize(1);
        } finally {
            exchange.release.countDown();
            executor.shutdownNow();
        }
    }

    @Test void unknownTakeProfitDoesNotCancelOrSafetyCloseAConfirmedStop() {
        exchange.writeIssue = "tp-lost";
        var close = mock(PositionCloseService.class);
        for (int i = 0; i < 2; i++) {
            var service = lifecycle();
            service.setPositionCloseService(close);
            AuthUserContext.runAs(OWNER, () -> service.runOnce(T.plusSeconds(30)));
        }
        verifyNoInteractions(close);
        assertThat(exchange.submitted).hasSize(2);
        assertThat(exchange.canceled).isEmpty();
        assertThat(intents()).extracting(TradeOrderEntity::getStatus)
                .containsExactlyInAnyOrder("PROTECTION_SUBMITTED", "RECONCILING");
    }

    @Test void sameOrderIdInDifferentOwnersAndVenuesHasIndependentClaims() {
        exchange.writeIssue = "lost";
        run();
        AuthUserContext.runAs("another-owner", () -> lifecycle().runOnce(T.plusSeconds(40)));
        var live = lifecycle();
        live.configureExchangeMode(new TradingProperties(TradingMode.LIVE, false, 120, false));
        AuthUserContext.runAs(OWNER, () -> live.runOnce(T.plusSeconds(41)));
        assertThat(exchange.submitted).hasSize(3).extracting(row -> row.get("algoClOrdId")).doesNotHaveDuplicates();
        assertThat(intents()).extracting(TradeOrderEntity::getExchangeMode).containsExactlyInAnyOrder("DEMO", "LIVE");
        assertThat(rows.findByUserNameAndPendingOrderIdOrderByCreatedAtAsc("another-owner", order.id().toString()))
                .hasSize(1);
    }

    @Test void cancellationAckAndDisappearingFromListingDoNotAuthorizeReplacement() {
        run();
        exchange.cancelIssue = "uncertain";
        var service = lifecycle();
        AuthUserContext.runAs(OWNER, () -> service.runOnce(T.plusSeconds(179 * 60)));
        assertThat(exchange.canceled).hasSize(1);
        String target = exchange.canceled.get(0);
        assertThat(exchange.lookups).contains(target);
        assertThat(exchange.submitted).hasSize(4);
        run();
        assertThat(exchange.submitted).hasSize(4);
        assertThat(intents()).filteredOn(r -> r.getClOrdId().equals(target)).singleElement()
                .extracting(TradeOrderEntity::getStatus).isEqualTo("RECONCILING");
        var original = exchange.submitted.stream().filter(p -> target.equals(p.get("algoClOrdId"))).findFirst().orElseThrow();
        exchange.detail.put(target, exchange.liveRow(original).put("state","canceled"));
        run();
        assertThat(exchange.submitted).hasSize(5).extracting(row -> row.get("algoClOrdId")).doesNotHaveDuplicates();
        assertThat(intents()).filteredOn(r -> r.getClOrdId().equals(target)).singleElement()
                .extracting(TradeOrderEntity::getStatus).isEqualTo("CANCELED");
    }

    @Test void partialTriggerIsNotLiveStopAndNeverCausesASecondAlgoPost() {
        run();
        String id = exchange.submitted.get(0).get("algoClOrdId");
        var partial = exchange.pending.get(id).put("state","partially_effective").put("actualSz","1");
        partial.putArray("ordIdList").add("child-1");
        exchange.detail.put(id, partial);
        run();
        run();
        assertThat(exchange.lookups).contains(id);
        assertThat(exchange.submitted).hasSize(4);
        assertThat(exchange.canceled).isEmpty();
        assertThat(order.status()).isNotEqualTo(OrderStatus.PROTECTION_SUBMITTED);
    }

    @Test void uncommittedIntentCannotAuthorizePostAndUnknownEmergencyCloseRemainsOwnedByRecovery() {
        var failing = mock(TradeOrderRepository.class);
        when(failing.saveAndFlush(any(TradeOrderEntity.class))).thenThrow(new IllegalStateException("write unavailable"));
        var close = mock(PositionCloseService.class);
        when(close.closePositionForSafety(any(), any(), anyString())).thenAnswer(call -> {
            order.markCloseSubmitted(null, "SAFETY_CLOSE_UNKNOWN");
            throw new IllegalStateException("lost close acknowledgement");
        });
        var service = lifecycle(failing);
        service.setPositionCloseService(close);
        AuthUserContext.runAs(OWNER, () -> {
            service.runOnce(T.plusSeconds(30));
            service.runOnce(T.plusSeconds(31));
        });
        assertThat(exchange.submitted).isEmpty();
        assertThat(order.status()).isEqualTo(OrderStatus.CLOSE_SUBMITTED);
        verify(close, times(1)).closePositionForSafety(any(), any(), anyString());
    }

    @Test void duplicateReceiptWithMatchingDetailsRecoversWithoutAnotherPost() {
        exchange.writeIssue = "duplicate-with-detail";
        run();
        run();
        assertThat(exchange.submitted).hasSize(4);
        assertThat(exchange.lookups).containsAll(exchange.submitted.stream().map(p -> p.get("algoClOrdId")).toList());
        assertThat(intents()).allMatch(r -> "PROTECTION_SUBMITTED".equals(r.getStatus()));
    }

    @Test void anAttachedStopMissingFromTheListingIsRecoveredByItsExactId() {
        String attached = OkxTradeAdapter.attachedStopLossClientOrderId(order);
        exchange.detail.put(attached, exchange.liveRow(Map.of("instId", SYMBOL, "algoClOrdId", attached,
                "side", "sell", "posSide", "long", "sz", "10", "slTriggerPx", "98", "slOrdPx", "-1")));
        run();
        run();
        assertThat(exchange.lookups).contains(attached);
        assertThat(exchange.submitted).hasSize(3).noneMatch(p -> p.containsKey("slTriggerPx"));
    }

    @Test void pendingAndDetailConflictIsNotPermissionToCreateTheNextTranche() {
        exchange.writeIssue = "tp-lost";
        run();
        var tp = exchange.submitted.get(1);
        String key = tp.get("algoClOrdId");
        exchange.pending.put(key, exchange.liveRow(tp).put("state", "partially_effective").put("actualSz", "1"));
        exchange.detail.put(key, exchange.liveRow(tp));
        exchange.writeIssue = "";
        run();
        assertThat(exchange.submitted).hasSize(2);
        assertThat(intents()).filteredOn(r -> key.equals(r.getClOrdId())).singleElement()
                .extracting(TradeOrderEntity::getStatus).isEqualTo("RECONCILING");
    }

    @Test void cancellationWithoutActualQuantityAndNoChildEvidenceIsInconclusive() {
        exchange.writeIssue = "lost";
        run();
        var sent = exchange.submitted.get(0);
        String key = sent.get("algoClOrdId");
        var missing = exchange.liveRow(sent).put("state", "canceled");
        missing.remove("actualSz");
        exchange.detail.put(key, missing);
        exchange.writeIssue = "";
        run();
        assertThat(exchange.submitted).hasSize(1);
        assertThat(intents()).singleElement().extracting(TradeOrderEntity::getStatus).isEqualTo("RECONCILING");
    }

    @Test void racingTransactionsCompeteForOneDatabaseGenerationEvenForDifferentQuantities() throws Exception {
        var bothRead = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var jobs = List.of("3", "10").stream().map(size -> (Callable<Boolean>) () -> {
                var store = new ProtectionIntents(rows);
                store.transactions(transactions);
                var row = new TradeOrderEntity();
                row.setPendingOrderId(order.id().toString());
                row.setUserName(OWNER);
                row.setExchangeMode("DEMO");
                row.setInstId(SYMBOL);
                row.setSide("sell");
                row.setPosSide("long");
                row.setOrdType("conditional");
                row.setTdMode("cross");
                row.setReduceOnly(true);
                row.setOrderRole("STOP_LOSS");
                row.setSize(new BigDecimal(size));
                row.setCreatedAt(T);
                row.setUpdatedAt(T);
                try {
                    store.claim(order, row, Set.of(), generation -> {
                        try { bothRead.await(5, TimeUnit.SECONDS); }
                        catch (Exception failure) { throw new AssertionError(failure); }
                        return "lc" + order.id().toString().replace("-", "").substring(0, 16) + generation + "SL";
                    });
                    return true;
                } catch (DataIntegrityViolationException lostClaim) {
                    return false;
                }
            }).toList();
            var results = pool.invokeAll(jobs, 10, TimeUnit.SECONDS);
            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(false, true);
            assertThat(intents()).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private static final class SimulatedProcessDeath extends Error {}

    private final class FakeExchange implements OkxOrderGateway {
        final List<Map<String,String>> submitted = new CopyOnWriteArrayList<>();
        final List<String> lookups = new CopyOnWriteArrayList<>(), canceled = new CopyOnWriteArrayList<>();
        final Map<String,ObjectNode> pending = new ConcurrentHashMap<>(), detail = new ConcurrentHashMap<>();
        final List<Boolean> committed = new CopyOnWriteArrayList<>(), externalTransactions = new CopyOnWriteArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        String pendingIssue = "", writeIssue = "", cancelIssue = "";
        boolean duplicateDetail;

        @Override public JsonNode placeOrder(Map<String,Object> request) { throw new AssertionError("unexpected entry"); }
        @Override public JsonNode currentOrders(Map<String,String> request) { return result(null); }
        @Override public JsonNode queryOrder(Map<String,String> request) {
            return result(JSON.createObjectNode().put("ordId", "entry-ord-1").put("instId",order.instId()).put("clOrdId", order.clientOrderId())
                    .put("state", "filled").put("accFillSz", "10").put("avgPx", "100"));
        }
        @Override public JsonNode currentAlgoOrders(Map<String,String> request) {
            if ("missing".equals(pendingIssue)) return null;
            var root = JSON.createObjectNode().put("code", "wrong-code".equals(pendingIssue) ? "1" : "0");
            if ("missing-code".equals(pendingIssue)) root.remove("code");
            if ("invalid-shape".equals(pendingIssue)) return root.put("data", "missing");
            var data = root.putArray("data");
            if ("malformed-row".equals(pendingIssue)) data.addObject().put("instId", SYMBOL);
            if ("foreign-only".equals(pendingIssue))
                data.addObject().put("instId", "ETH-USDT-SWAP").put("state", "live").put("algoId", "foreign");
            if ("duplicate-row".equals(pendingIssue))
                for (int i = 0; i < 2; i++) data.addObject().put("instId", SYMBOL).put("state", "live").put("algoId", "same");
            if ("truncated".equals(pendingIssue))
                for (int i = 0; i < 100; i++) data.addObject().put("instId", SYMBOL).put("state", "live")
                        .put("algoId", "existing" + i).put("algoClOrdId", "other" + i);
            pending.values().forEach(data::add);
            return root;
        }
        @Override public JsonNode queryAlgoOrder(Map<String,String> request) {
            String key = request.get("algoClOrdId");
            externalTransactions.add(TransactionSynchronizationManager.isActualTransactionActive());
            lookups.add(key);
            var answer=result(detail.get(key));
            if (duplicateDetail && detail.containsKey(key)) answer.withArray("data").add(detail.get(key).deepCopy());
            return answer;
        }
        @Override public JsonNode cancelAlgoOrder(Map<String,String> request) {
            String key = request.get("algoClOrdId");
            canceled.add(key);
            var formerlyLive = pending.remove(key);
            if (formerlyLive != null && !"uncertain".equals(cancelIssue))
                detail.put(key, formerlyLive.put("state", "canceled"));
            return result(JSON.createObjectNode().put("sCode", "0"));
        }
        @Override public JsonNode placeAlgoOrder(Map<String,String> request) {
            String key = request.get("algoClOrdId");
            submitted.add(Map.copyOf(request));
            externalTransactions.add(TransactionSynchronizationManager.isActualTransactionActive());
            committed.add(intents().stream().anyMatch(row -> row.getClOrdId().equals(key)
                    && row.getStatus().equals("RECONCILING") && row.getExchangeMode().equals("DEMO")));
            var live = liveRow(request);
            switch (writeIssue) {
                case "crash" -> throw new SimulatedProcessDeath();
                case "lost" -> throw new IllegalStateException("response lost");
                case "duplicate" -> throw OkxApiRejectedException.fromResponse("51016", "duplicate");
                case "duplicate-with-detail" -> {
                    detail.put(key, live);
                    throw OkxApiRejectedException.fromResponse("51016", "duplicate");
                }
                case "null" -> { return null; }
                case "block" -> {
                    entered.countDown();
                    try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    throw new IllegalStateException("unknown");
                }
                case "tp-lost" -> {
                    if (request.containsKey("tpTriggerPx")) throw new IllegalStateException("response lost");
                    pending.put(key, live);
                }
                case "partial" -> detail.put(key, live.put("state", "partially_effective").put("actualSz", "1"));
                case "wrong-id" -> detail.put(key, live.put("algoClOrdId", "other"));
                case "wrong-quantity" -> detail.put(key, live.put("sz", "1"));
                case "wrong-trigger" -> detail.put(key, live.put("slTriggerPx", "80"));
                case "missing-sl-execution" -> {
                    live.remove("slOrdPx");
                    detail.put(key, live);
                }
                case "wrong-sl-execution" -> detail.put(key, live.put("slOrdPx", "90"));
                default -> pending.put(key, live);
            }
            return result(JSON.createObjectNode().put("sCode", "0").put("algoId", "a" + key).put("algoClOrdId", key));
        }
        ObjectNode liveRow(Map<String,String> request) {
            var item = JSON.createObjectNode();
            request.forEach(item::put);
            return item.put("algoId", "a" + request.get("algoClOrdId")).put("state", "live").put("actualSz", "0");
        }
        ObjectNode result(JsonNode row) {
            var response = JSON.createObjectNode().put("code", "0");
            var data = response.putArray("data");
            if (row != null) data.add(row);
            return response;
        }
    }
}

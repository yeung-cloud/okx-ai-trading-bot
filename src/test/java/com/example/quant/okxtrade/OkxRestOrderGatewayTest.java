package com.example.quant.okxtrade;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.agent.platform.PreTradeRiskEngine;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.system.TradingEngineState;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OkxRestOrderGatewayTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ENTRY_ACCOUNT_CHANGED","MARKET_UNTRUSTED","ENTRY_SIGNAL_STALE"})
    void rejectsAndRecordsAChangedLeverageApprovalAfterWaitingForTransport(String fault) {
        var clock = new com.example.quant.latency.ExecutionPulse();
        var readiness = new TradingReadinessService();
        readiness.update(TradingEngineState.READY, "READY");
        var client = mock(OkxRestClient.class);
        var gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
        org.springframework.test.util.ReflectionTestUtils.setField(gateway, "pulse", clock);
        gateway.configureEntryRisk(mock(PreTradeRiskEngine.class));
        var data = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:lev_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(data);
        var journal = new DecisionJournal(new org.springframework.jdbc.core.JdbcTemplate(data),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(data),
                new com.fasterxml.jackson.databind.ObjectMapper(), new TradingProperties(TradingMode.DEMO, true, 120, false));
        gateway.configureJournal(journal);
        var posted = new java.util.concurrent.atomic.AtomicBoolean();
        Map<String,String> payload = Map.of("instId","ETH-USDT-SWAP","mgnMode","isolated","lever","5");
        when(client.privatePost(eq("/api/v5/account/set-leverage"),eq(payload),
                org.mockito.ArgumentMatchers.any(Runnable.class))).thenAnswer(call -> {
            if ("ENTRY_ACCOUNT_CHANGED".equals(fault)) clock.invalidateAccount("alice");
            if ("MARKET_UNTRUSTED".equals(fault)) {
                clock.marketTrust("ETH-USDT-SWAP",false,"GAP");
                clock.marketTrust("ETH-USDT-SWAP",true,null);
            }
            ((Runnable)call.getArgument(2)).run();
            posted.set(true);
            return JsonNodeFactory.instance.objectNode();
        });
        try {
            AuthUserContext.runAs("alice", () -> {
                gateway.prepareEntry("lev21","ETH-USDT-SWAP","SHORT",4L,Map.of("price",BigDecimal.TEN));
                try (var check = EntryObservation.beforeFixedLeverage("ETH-USDT-SWAP", () -> {
                    if ("ENTRY_SIGNAL_STALE".equals(fault)) throw new IllegalStateException("ENTRY_SIGNAL_STALE: obsolete");
                })) {
                    assertThatThrownBy(() -> gateway.setEntryLeverage(payload, "lev21")).hasMessageContaining(fault);
                }
                assertThat(posted).isFalse();
                var rows = journal.timeline("lev21",10);
                assertThat(rows).extracting(DecisionJournal.Event::stage).containsExactly("REJECTED","LEVERAGE","PREPARED");
                assertThat(rows.get(0).reason()).isEqualTo(fault);
                assertThat(rows.get(0).facts().path("phase").asText()).isEqualTo("SET_LEVERAGE");
                assertThat(rows.get(0).agentId()).isEqualTo(4L);
                assertThat(rows.get(0).direction()).isEqualTo("SHORT");
            });
            AuthUserContext.runAs("bob", () -> assertThat(journal.timeline("lev21",10)).isEmpty());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "shutdown");
        }
    }

    @Test
    void explicitExchangeErrorsAreNeverAcknowledgedAndMissingIdsRemainUnknown() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(OkxRestOrderGateway.receiptStage(mapper.readTree(
                "{\"code\":\"0\",\"data\":[{\"ordId\":\"44\",\"sCode\":\"51008\"}]}"))).isEqualTo("EXCHANGE_REJECTED");
        assertThat(OkxRestOrderGateway.receiptStage(mapper.readTree(
                "{\"code\":\"0\",\"data\":[{\"sCode\":\"0\"}]}"))).isEqualTo("UNKNOWN");
        assertThat(OkxRestOrderGateway.receiptStage(mapper.readTree(
                "{\"code\":\"0\",\"data\":[{\"ordId\":\"44\",\"sCode\":\"0\"}]}"))).isEqualTo("ACK");
    }

    @Test
    void unknownExchangeAndDuplicateIdsStayPendingAtBothResponseLevels() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String code : java.util.List.of("51016", "50004", "50001", "51149", "50013", "50026")) {
            var root = mapper.createObjectNode().put("code", code);
            assertThat(OkxRestOrderGateway.receiptStage(root)).as("top level %s", code).isEqualTo("UNKNOWN");
            root.put("code","0").putArray("data").addObject().put("sCode",code);
            assertThat(OkxRestOrderGateway.receiptStage(root)).as("item %s", code).isEqualTo("UNKNOWN");
        }
        assertThat(OkxRestOrderGateway.receiptStage(mapper.createObjectNode().put("code","1"))).isEqualTo("UNKNOWN");
    }

    @Test
    void accountDeltaOrGapInsideLimiterMustDiscardOldApproval() throws Exception {
        for (String trigger : List.of("ACCOUNT","GAP","GAP_RECOVERED","LEASE_LOST","OTHER")) {
            var clock = new com.example.quant.latency.ExecutionPulse();
            var readiness = new TradingReadinessService();
            readiness.update(TradingEngineState.READY, "READY");
            var client = mock(OkxRestClient.class);
            var gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
            org.springframework.test.util.ReflectionTestUtils.setField(gateway, "pulse", clock);
            var lease = mock(com.example.quant.agent.platform.SingleSymbolAccountLock.class);
            org.springframework.test.util.ReflectionTestUtils.setField(gateway,"accountLock",lease);
            var risk = mock(PreTradeRiskEngine.class);
            gateway.configureEntryRisk(risk);
            var data = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    "jdbc:h2:mem:wire_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(data);
            DecisionJournal journal = new DecisionJournal(new org.springframework.jdbc.core.JdbcTemplate(data),
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(data),
                    new com.fasterxml.jackson.databind.ObjectMapper(), new TradingProperties(TradingMode.DEMO, true, 120, false));
            gateway.configureJournal(journal);
            Map<String,Object> order = Map.of("instId","ETH-USDT-SWAP","side","buy","sz","1","clOrdId","v21");
            when(risk.verify(order,TradingMode.DEMO)).thenReturn(new PreTradeRiskEngine.Approval(Map.of("price","100"),()->{}));
            var sent = new java.util.concurrent.atomic.AtomicInteger();
            var ack = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                    "{\"code\":\"0\",\"data\":[{\"ordId\":\"11\",\"sCode\":\"0\",\"clOrdId\":\"v21\"}]}");
            when(client.privatePost(org.mockito.ArgumentMatchers.eq("/api/v5/trade/order"),
                    org.mockito.ArgumentMatchers.eq(order), org.mockito.ArgumentMatchers.any(Runnable.class))).thenAnswer(call -> {
                if (trigger.startsWith("GAP")) {
                    clock.marketTrust("ETH-USDT-SWAP",false,"SEQUENCE_GAP");
                    if (trigger.endsWith("RECOVERED")) clock.marketTrust("ETH-USDT-SWAP",true,"BACKFILLED");
                }
                else if ("LEASE_LOST".equals(trigger))
                    org.mockito.Mockito.doThrow(new IllegalStateException("ACCOUNT_ENTRY_LEASE_LOST"))
                            .doNothing().when(lease).requireEntryLease("alice");
                else clock.account("OTHER".equals(trigger)?"bob":"alice",null,"FILL",null,java.time.Instant.now());
                ((Runnable)call.getArgument(2)).run();
                sent.incrementAndGet();
                return ack;
            });
            AuthUserContext.runAs("alice",()->{
                gateway.prepareEntry("v21","ETH-USDT-SWAP","LONG",4L,Map.of("price",BigDecimal.TEN));
                if ("OTHER".equals(trigger)) assertThat(gateway.placeOrder(order)).isSameAs(ack);
                else assertThatThrownBy(()->gateway.placeOrder(order)).isInstanceOf(OrderNotSubmittedException.class)
                        .hasMessageContaining(trigger.startsWith("GAP") ? "MARKET_UNTRUSTED"
                                : trigger.equals("LEASE_LOST") ? "ACCOUNT_ENTRY_LEASE_LOST" : "ENTRY_ACCOUNT_CHANGED");
            });
            assertThat(sent.get()).isEqualTo("OTHER".equals(trigger)?1:0);
            AuthUserContext.runAs("alice",()->{
                if (!"OTHER".equals(trigger)) {
                    clock.marketTrust("ETH-USDT-SWAP",true,"BACKFILLED");
                    org.mockito.Mockito.doAnswer(call -> {
                        ((Runnable)call.getArgument(2)).run();
                        sent.incrementAndGet();
                        return ack;
                    }).when(client).privatePost(eq("/api/v5/trade/order"),eq(order),
                            org.mockito.ArgumentMatchers.any(Runnable.class));
                    gateway.prepareEntry("v21","ETH-USDT-SWAP","LONG",4L,Map.of("price",BigDecimal.TEN));
                    assertThat(gateway.placeOrder(order)).isSameAs(ack);
                }
                assertThatThrownBy(() -> gateway.placeOrder(order)).isInstanceOf(OrderNotSubmittedException.class);
                assertThat(sent.get()).isOne();
            });
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal,"shutdown");
        }
    }

    @Test
    void journalFailureBlocksNewExposureAtTheGatewayAndRecoveryRequiresNewRiskApproval() {
        var client = mock(OkxRestClient.class);
        var readiness = new TradingReadinessService();
        readiness.update(TradingEngineState.READY, "READY");
        var gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
        var risk = mock(PreTradeRiskEngine.class);
        gateway.configureEntryRisk(risk);
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:entry_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var journal = new DecisionJournal(new org.springframework.jdbc.core.JdbcTemplate(source),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
                new com.fasterxml.jackson.databind.ObjectMapper(), new TradingProperties(TradingMode.DEMO, true, 120, false));
        gateway.configureJournal(journal);
        Map<String, Object> order = Map.of("instId", "BTC-USDT-SWAP", "side", "buy", "sz", "1", "clOrdId", "order1");
        var check = mock(Runnable.class);
        Map<String, Object> facts = Map.of("price", BigDecimal.TEN);
        when(risk.verify(order, TradingMode.DEMO)).thenReturn(new PreTradeRiskEngine.Approval(facts, check));
        AuthUserContext.runAs("alice", () -> {
            assertThatThrownBy(() -> gateway.placeOrder(order)).isInstanceOf(OrderNotSubmittedException.class)
                    .hasMessageContaining("JOURNAL_COMMIT_FAILED");
            verifyNoInteractions(client, check);
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
            gateway.prepareEntry("order1", "BTC-USDT-SWAP", "LONG", 4L, facts);
            org.mockito.Mockito.doAnswer(call -> {
                assertThat(journal.timeline("order1", 2)).extracting(DecisionJournal.Event::stage)
                        .containsExactly("AUTHORIZED", "PREPARED");
                return null;
            }).when(check).run();
            when(client.privatePost(org.mockito.ArgumentMatchers.eq("/api/v5/trade/order"),
                    org.mockito.ArgumentMatchers.eq(order), org.mockito.ArgumentMatchers.any(Runnable.class))).thenAnswer(call -> {
                ((Runnable) call.getArgument(2)).run(); // transport callback precedes any acknowledgement
                return null;
            });
            gateway.placeOrder(order);
        });
        var sequence = org.mockito.Mockito.inOrder(risk, check, client);
        sequence.verify(risk, org.mockito.Mockito.times(2)).verify(order, TradingMode.DEMO);
        sequence.verify(check).run();
        var beforeSend = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        sequence.verify(client).privatePost(org.mockito.ArgumentMatchers.eq("/api/v5/trade/order"),
                org.mockito.ArgumentMatchers.eq(order), beforeSend.capture());
        sequence.verify(check).run();
        AuthUserContext.runAs("alice", () -> {
            org.mockito.Mockito.verify(check, org.mockito.Mockito.times(2)).run();
            readiness.update(TradingEngineState.DEGRADED, "RECONCILING");
            assertThatThrownBy(() -> beforeSend.getValue().run()).isInstanceOf(OrderNotSubmittedException.class)
                    .hasMessageContaining("ENTRY_NOT_READY");
            readiness.update(TradingEngineState.READY, "READY");
            org.mockito.Mockito.doThrow(new IllegalStateException("KILL_SWITCH_ACTIVE")).when(risk).requireEntriesEnabled();
            assertThatThrownBy(() -> beforeSend.getValue().run()).isInstanceOf(OrderNotSubmittedException.class)
                    .hasMessageContaining("KILL_SWITCH_ACTIVE");
        });
    }

    @Test
    void aStalledReceiptObservationDoesNotHoldUpEntryProtection() throws Exception {
        var client = mock(OkxRestClient.class);
        var readiness = new TradingReadinessService();
        readiness.update(TradingEngineState.READY, "READY");
        var gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
        var risk = mock(PreTradeRiskEngine.class);
        gateway.configureEntryRisk(risk);
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:slow_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var timeout = java.util.concurrent.TimeUnit.SECONDS;
        var db = new org.springframework.jdbc.core.JdbcTemplate(source) {
            @Override public int update(String sql, Object... args) {
                if (args.length > 7 && "ACK".equals(args[7])) {
                    started.countDown();
                    try { release.await(5, timeout); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                return super.update(sql, args);
            }
        };
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var journal = new DecisionJournal(db, new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
                mapper, new TradingProperties(TradingMode.DEMO,true,60,false));
        gateway.configureJournal(journal);
        Map<String,Object> order = Map.of("instId","BTC-USDT-SWAP","side","buy","sz","1","clOrdId","slow1");
        var receipt = mapper.readTree("{\"code\":\"0\",\"data\":[{\"ordId\":\"11\",\"sCode\":\"0\",\"clOrdId\":\"slow1\"}]}");
        when(client.privatePost(org.mockito.ArgumentMatchers.eq("/api/v5/trade/order"),
                org.mockito.ArgumentMatchers.eq(order), org.mockito.ArgumentMatchers.any(Runnable.class))).thenAnswer(call -> {
            ((Runnable)call.getArgument(2)).run();
            return receipt;
        });
        when(risk.verify(order,TradingMode.DEMO)).thenReturn(new PreTradeRiskEngine.Approval(Map.of("price","100"),()->{}));
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> AuthUserContext.callAs("alice", () -> {
                gateway.prepareEntry("slow1","BTC-USDT-SWAP","LONG",6L,Map.of("price","100"));
                return gateway.placeOrder(order);
            }));
            assertThat(started.await(3,timeout)).isTrue();
            assertThat(result.get(1,timeout)).isSameAs(receipt);
            var beforeRelease = java.time.Instant.now();
            assertThat(AuthUserContext.callAs("alice",()->journal.timeline("slow1",10)))
                    .extracting(DecisionJournal.Event::stage).containsExactly("AUTHORIZED","PREPARED");
            release.countDown();
            org.awaitility.Awaitility.await().atMost(3,timeout).untilAsserted(() -> {
                var events = AuthUserContext.callAs("alice",()->journal.timeline("slow1",10));
                assertThat(events).hasSize(3);
                assertThat(events.get(0).stage()).isEqualTo("ACK");
                assertThat(events.get(0).at()).isBeforeOrEqualTo(beforeRelease.plusNanos(1000));
            });
        } finally {
            release.countDown();
            executor.shutdownNow();
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "shutdown");
        }
    }

    @Test
    void readyAloneCannotAuthorizeEntriesOrLeverage() {
        OkxRestClient client = mock(OkxRestClient.class);
        TradingReadinessService readiness = new TradingReadinessService();
        readiness.update(TradingEngineState.READY, "READY");
        var gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
        assertThatThrownBy(() -> gateway.placeOrder(Map.of())).hasMessageContaining("ENTRY_GUARD_UNAVAILABLE");
        assertThatThrownBy(() -> gateway.placeAlgoOrder(Map.of())).hasMessageContaining("ALGO_ENTRY_NOT_AUTHORIZED");
        var risk = mock(com.example.quant.agent.platform.PreTradeRiskEngine.class);
        gateway.configureEntryRisk(risk);
        org.mockito.Mockito.doThrow(new IllegalStateException("KILL_SWITCH_ACTIVE")).when(risk).requireEntriesEnabled();
        assertThatThrownBy(() -> gateway.setLeverage(Map.of())).hasMessageContaining("KILL_SWITCH_ACTIVE");
        org.mockito.Mockito.doAnswer(call -> {
            readiness.update(TradingEngineState.DEGRADED, "DISCONNECTED");
            return null;
        }).when(risk).verify(Map.of(), TradingMode.DEMO);
        assertThatThrownBy(() -> gateway.placeOrder(Map.of())).isInstanceOf(OrderNotSubmittedException.class);
        verifyNoInteractions(client);
    }

    @Test
    void hedgeAmendValidatesTheActualLegAndOmitsLocalSideFromTheWire() {
        OkxRestClient client = mock(OkxRestClient.class);
        var shortPosition = new PositionSummary("BTC-USDT-SWAP", "short", "3", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, "cross", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ONE, "OKX_DEMO", "MANAGED", "LOCAL_FILLS");
        var gateway = gateway(client, new TradingReadinessService(), TradingMode.DEMO, List.of(shortPosition));
        var context = TradingOperationContext.of(TradingOperationType.AMEND_PROTECTION, "alice", "order", "plan");
        var amend = Map.of("instId", "BTC-USDT-SWAP", "posSide", "short", "algoClOrdId", "stop123",
                "reqId", "amend123", "newSlTriggerPx", "10", "newSz", "3");
        AuthUserContext.runAs("alice", () -> gateway.amendAlgoOrder(amend, context.withDirection("short")));
        var wire = new LinkedHashMap<>(amend);
        wire.remove("posSide");
        verify(client).privatePost("/api/v5/trade/amend-algos", wire);
        assertThatThrownBy(() -> AuthUserContext.runAs("alice", () ->
                gateway.amendAlgoOrder(amend, context.withDirection("long"))))
                .hasMessageContaining("POSITION_DIRECTION_CHANGED");
    }

    @Test
    void isolatedAmendValidatesTheIsolatedPositionWhenCrossPositionIsListedFirst() {
        OkxRestClient client = mock(OkxRestClient.class);
        var cross = new PositionSummary("BTC-USDT-SWAP", "net", "-1", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, "cross", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ONE, "OKX_DEMO", "UNMANAGED", "");
        var isolated = new PositionSummary("BTC-USDT-SWAP", "net", "-3", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, "isolated", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ONE, "OKX_DEMO", "MANAGED", "");
        var gateway = gateway(client, new TradingReadinessService(), TradingMode.DEMO, List.of(cross, isolated));
        var ctx = new TradingOperationContext(TradingOperationType.AMEND_PROTECTION,"alice","order","plan","short");
        var amend = Map.of("instId","BTC-USDT-SWAP","posSide","net","tdMode","isolated","algoId","123","newSz","3");
        AuthUserContext.runAs("alice",() -> gateway.amendAlgoOrder(amend,ctx));
        verify(client).privatePost("/api/v5/trade/amend-algos", Map.of("instId","BTC-USDT-SWAP","algoId","123","newSz","3"));
    }

    @Test
    void fallsBackToHistoricalFillsWhenRecentWindowIsEmpty() {
        OkxRestClient client = mock(OkxRestClient.class);
        OkxRestOrderGateway gateway = new OkxRestOrderGateway(client);
        Map<String, String> payload = Map.of(
                "instType", "SWAP",
                "instId", "XAU-USDT-SWAP",
                "ordId", "3826856731638407168"
        );
        String query = "?instType=SWAP&instId=XAU-USDT-SWAP&ordId=3826856731638407168";
        var recent = JsonNodeFactory.instance.objectNode()
                .set("data", JsonNodeFactory.instance.arrayNode());
        var historical = JsonNodeFactory.instance.objectNode()
                .set("data", JsonNodeFactory.instance.arrayNode()
                        .add(JsonNodeFactory.instance.objectNode().put("tradeId", "421495631")));
        when(client.privateGet("/api/v5/trade/fills" + query)).thenReturn(recent);
        when(client.privateGet("/api/v5/trade/fills-history" + query)).thenReturn(historical);

        assertThat(gateway.fills(payload)).isSameAs(historical);

        verify(client).privateGet("/api/v5/trade/fills" + query);
        verify(client).privateGet("/api/v5/trade/fills-history" + query);
    }

    @Test
    void reconcilesAllOrderFillsUsingBillCursorWithoutDoubleCountingAcrossPages() {
        OkxRestClient client = mock(OkxRestClient.class);
        var gateway = new OkxRestOrderGateway(client);
        String path = "/api/v5/trade/fills?instType=SWAP&instId=INJ-USDT-SWAP&ordId=close9";
        var first = JsonNodeFactory.instance.objectNode();
        var rows = first.putArray("data");
        for (int i = 0; i < 100; i++) {
            rows.addObject().put("billId", "bill" + i).put("tradeId", "trade" + i)
                    .put("instId", "INJ-USDT-SWAP").put("ordId", "close9").put("fillSz", i == 0 ? "13810" : "1");
        }
        var next = JsonNodeFactory.instance.objectNode();
        var later = next.putArray("data");
        later.add(rows.get(99));
        later.addObject().put("billId", "earlier").put("tradeId", "other").put("instId", "INJ-USDT-SWAP")
                .put("ordId", "close9").put("fillSz", "8996");
        when(client.privateGet(path)).thenReturn(first);
        when(client.privateGet(path + "&after=bill99")).thenReturn(next);
        var fills = new OkxCurrentOrderService(gateway).fills("INJ-USDT-SWAP", "close9");
        assertThat(fills).hasSize(101);
        assertThat(fills.stream().map(OkxCurrentOrderService.Fill::fillSize)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("22905");
        when(client.privateGet(path + "&after=bill99")).thenReturn(first);
        assertThatThrownBy(() -> new OkxCurrentOrderService(gateway).fills("INJ-USDT-SWAP", "close9"))
                .hasMessageContaining("分页游标重复");
    }

    @Test
    void gatewayWithoutExplicitLiveModeFailsClosedForEveryMutation() {
        OkxRestClient client = mock(OkxRestClient.class);
        OkxRestOrderGateway gateway = new OkxRestOrderGateway(client);

        assertDisabled(() -> gateway.setLeverage(Map.of()));
        assertDisabled(() -> gateway.placeOrder(Map.of()));
        assertDisabled(() -> gateway.placeAlgoOrder(Map.of()));
        assertDisabled(() -> gateway.cancelOrder(Map.of()));
        assertDisabled(() -> gateway.cancelAlgoOrder(Map.of()));
        assertDisabled(() -> gateway.closePosition(Map.of()));
        verifyNoInteractions(client);
    }

    @Test
    void readyAllowsCloseWhileDegradedStillRejectsOpen() {
        OkxRestClient client = mock(OkxRestClient.class);
        TradingReadinessService readiness = new TradingReadinessService();
        PositionSummary position = new PositionSummary(
                "BTC-USDT-SWAP", "long", "5", new BigDecimal("100"), BigDecimal.ZERO,
                BigDecimal.ONE, BigDecimal.ONE, "cross", BigDecimal.TEN, BigDecimal.ZERO,
                new BigDecimal("500"), BigDecimal.ONE, "OKX_DEMO", "MANAGED", "MATCHED_LOCAL_FILL");
        OkxRestOrderGateway gateway = gateway(client, readiness, TradingMode.DEMO, List.of(position));
        Map<String, String> close = closePayload();
        when(client.privatePost("/api/v5/trade/close-position", close))
                .thenReturn(JsonNodeFactory.instance.objectNode());
        readiness.update(TradingEngineState.READY, "READY");

        TradingOperationContext closeContext = TradingOperationContext.of(
                TradingOperationType.CLOSE_POSITION, "alice", "pending-1", "plan-1");
        AuthUserContext.runAs("alice", () -> gateway.closePosition(close, closeContext));

        verify(client).privatePost("/api/v5/trade/close-position", close);
        readiness.update(TradingEngineState.DEGRADED, "WS_NOT_READY");
        assertThatThrownBy(() -> gateway.placeOrder(Map.of(
                "instId", "BTC-USDT-SWAP", "side", "buy", "sz", "1", "clOrdId", "OPENstable")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("新增风险操作已阻断");
    }

    @Test
    void readyStillRejectsReductionWithoutManagedPositionProof() {
        OkxRestClient client = mock(OkxRestClient.class);
        TradingReadinessService readiness = new TradingReadinessService();
        OkxRestOrderGateway gateway = gateway(client, readiness, TradingMode.DEMO, List.of());
        readiness.update(TradingEngineState.READY, "READY");
        TradingOperationContext context = TradingOperationContext.of(
                TradingOperationType.CLOSE_POSITION, "alice", "pending-1", "plan-1");

        assertThatThrownBy(() -> AuthUserContext.runAs("alice", () -> gateway.closePosition(closePayload(), context)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("POSITION_NOT_CONFIRMED");
        verifyNoInteractions(client);
    }

    @Test
    void closePositionSnapshotFailureIsKnownBeforeThePost() {
        OkxRestClient client = mock(OkxRestClient.class);
        PositionSnapshotService positions = mock(PositionSnapshotService.class);
        when(positions.positions()).thenThrow(new IllegalStateException("OKX HTTP 429"));
        var trading = new TradingProperties(TradingMode.DEMO, true, 120, false);
        var gateway = new OkxRestOrderGateway(client, trading);
        gateway.configureExposureReductionGuard(new ExposureReductionGuard(positions, trading));
        var context = TradingOperationContext.of(TradingOperationType.CLOSE_POSITION, "alice", "pending-1", "plan-1");

        assertThatThrownBy(() -> AuthUserContext.runAs("alice", () -> gateway.closePosition(closePayload(), context)))
                .isInstanceOf(OrderNotSubmittedException.class)
                .hasMessageContaining("POSITION_SNAPSHOT_UNAVAILABLE");
        verifyNoInteractions(client);
    }

    @Test
    void degradedAllowsOnlyVerifiedContextualRiskReduction() {
        OkxRestClient client = mock(OkxRestClient.class);
        TradingReadinessService readiness = new TradingReadinessService();
        PositionSummary position = new PositionSummary(
                "BTC-USDT-SWAP", "long", "5", new BigDecimal("100"), BigDecimal.ZERO,
                BigDecimal.ONE, BigDecimal.ONE, "cross", BigDecimal.TEN, BigDecimal.ZERO,
                new BigDecimal("500"), BigDecimal.ONE, "OKX_DEMO", "MANAGED", "MATCHED_LOCAL_FILL");
        OkxRestOrderGateway gateway = gateway(client, readiness, TradingMode.DEMO, List.of(position));
        readiness.update(TradingEngineState.DEGRADED, "WS_NOT_READY");
        Map<String, String> close = closePayload();
        when(client.privatePost("/api/v5/trade/close-position", close))
                .thenReturn(JsonNodeFactory.instance.objectNode());
        TradingOperationContext context = TradingOperationContext.of(
                TradingOperationType.CLOSE_POSITION, "alice", "pending-1", "plan-1");

        AuthUserContext.runAs("alice", () -> gateway.closePosition(close, context));

        verify(client).privatePost("/api/v5/trade/close-position", close);
    }

    private static OkxRestOrderGateway gateway(OkxRestClient client, TradingReadinessService readiness,
                                                TradingMode mode, List<PositionSummary> positions) {
        OkxRestOrderGateway gateway = new OkxRestOrderGateway(
                client, new TradingProperties(mode, true, 120, false));
        PositionSnapshotService snapshots = mock(PositionSnapshotService.class);
        when(snapshots.positions()).thenReturn(positions);
        gateway.configureTradingReadiness(readiness);
        gateway.configureExposureReductionGuard(new ExposureReductionGuard(
                snapshots, new TradingProperties(mode, true, 120, false)));
        return gateway;
    }

    private static Map<String, String> closePayload() {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instId", "BTC-USDT-SWAP");
        payload.put("posSide", "long");
        payload.put("mgnMode", "cross");
        payload.put("clOrdId", "CLOSEstable");
        return payload;
    }

    private static void assertDisabled(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("实盘交易已禁用");
    }
}

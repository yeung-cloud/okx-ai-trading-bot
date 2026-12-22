package com.example.quant.okxtrade;

import com.example.quant.agent.audit.AgentAuditLogger;
import com.example.quant.agent.execution.TradeOrderRecordService;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.agent.journal.FillJournalRelay;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.*;
import com.example.quant.ledger.TradeFillLedgerService;
import com.example.quant.order.PendingOrder;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {"trading.mode=DEMO",
        "spring.datasource.url=jdbc:h2:mem:okx_recovery;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({DecisionJournal.class, TradeOrderRecordService.class, TradeFillLedgerService.class,
        org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RecoveredOrderJournalTest {
    @MockBean AgentAuditLogger audit;
    @Autowired TradeOrderRecordService records;
    @Autowired TradeOrderRepository orders;
    @Autowired TradeFillLedgerService ledger;
    @Autowired TradingProperties settings;
    @Autowired DecisionJournal journal;
    @Autowired JdbcTemplate db;
    @Autowired com.example.quant.ledger.TradeFillRepository fills;
    @Autowired com.example.quant.ledger.AccountBillRepository bills;
    @Autowired com.example.quant.account.ClosePositionRecordRepository closes;
    @Autowired com.example.quant.agent.platform.SingleSymbolTradeRecordRepository fixed;
    @Autowired com.example.quant.agent.platform.SingleSymbolExecutionFillRepository fixedFills;
    @Autowired com.example.quant.order.PendingOrderRepository pending;
    @Autowired com.example.quant.risk.DailyRiskEntryClaimRepository claims;

    final String owner = "u-" + UUID.randomUUID();
    final PendingOrder order = OkxTradeAdapterTest.order();
    final String client = "C" + UUID.randomUUID().toString().replace("-","").substring(0,26);
    final String ord = "O" + client;
    final String symbol = order.instId();
    final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach void authorizeOriginal() {
        assertThat(settings.mode()).isEqualTo(TradingMode.DEMO);
        AuthUserContext.setCurrentUsername(owner);
        order.applyBudgetReservation(new BigDecimal("250"), UUID.randomUUID(), "{}",client);
        order.setExecutableContractQuantity(BigDecimal.valueOf(5));
        order.markUnknownSubmitStatus("TIMEOUT");
        journal.prepare(client,symbol,"LONG",8L,"scan",Map.of("price","100","pendingId",order.id()));
        journal.authorize(Map.of("clOrdId", client, "instId",symbol,"side","buy","tdMode","cross",
                        "posSide","long", "ordType","limit","sz","5","px","100"),
                Map.of("price","100","size","5","pendingId",order.id()));
        var history = json.createObjectNode().put("code","0");
        var items = history.putArray("data");
        items.addObject().put("instId",symbol).put("clOrdId","different").put("ordId","unrelated");
        items.addObject().put("instId",symbol).put("clOrdId",client).put("ordId",ord)
                .put("ordType","limit").put("tdMode","cross").put("side","buy").put("posSide","long")
                .put("sz","5").put("px","100").put("reduceOnly",false).put("state","filled")
                .put("accFillSz","5").put("uTime",String.valueOf(System.currentTimeMillis()));
        when(gateway.queryOrder(any())).thenThrow(new IllegalStateException("51603"));
        when(gateway.queryOrderHistory(any())).thenReturn(history);
    }

    @AfterEach void clear() { AuthUserContext.clear(); }

    private OkxTradeAdapter adapter() {
        var adapter = new OkxTradeAdapter(gateway,records,
                symbol -> {throw new AssertionError("must not apply today's lot size");},
                () -> {throw new AssertionError("must not infer the past position mode from the current account");},
                new AgentProperties(),settings);
        ReflectionTestUtils.setField(adapter,"journal",journal);
        return adapter;
    }

    @Test void archiveReceiptRestoresOneOrderAndReconcilesItsActualFillsExactlyOnce() {
        var adapter = adapter();
        assertThat(adapter.recoverUnknownSubmitStatus(order).filled()).isTrue();
        assertThat(adapter.recoverUnknownSubmitStatus(order).filled()).isTrue();
        var restored = orders.findByUserNameAndPendingOrderIdOrderByCreatedAtAsc(owner,order.id().toString());
        assertThat(restored).singleElement().satisfies(r -> {
            assertThat(r.getOkxOrdId()).isEqualTo(ord);
            assertThat(r.getStatus()).isEqualTo("FILLED");
            assertThat(r.getFilledSize()).isEqualByComparingTo("5");
            assertThat(r.getAverageFillPrice()).isNull();
        });
        var service = mock(OkxCurrentOrderService.class);
        when(service.hasCredentials()).thenReturn(true);
        when(service.fills(symbol,ord)).thenReturn(List.of(
                new OkxCurrentOrderService.Fill("p1","buy","long",BigDecimal.valueOf(99),BigDecimal.ONE,
                        BigDecimal.ZERO,"USDT",BigDecimal.ZERO,Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)),
                new OkxCurrentOrderService.Fill("p2","buy","long",BigDecimal.valueOf(98),BigDecimal.valueOf(4),
                        BigDecimal.ZERO,"USDT",BigDecimal.ZERO,Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS))));
        var sync = new OkxCurrentOrderSyncService(service,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        sync.syncOnce();
        sync.syncOnce();
        assertThat(ledger.fillsForPendingOrder(owner,order.id().toString())).hasSize(2);
        try (var relay = new FillJournalRelay(db,journal,settings)) {
            ReflectionTestUtils.invokeMethod(relay,"drain");
            ReflectionTestUtils.invokeMethod(relay,"drain");
            assertThat(relay.pending()).isFalse();
        }
        assertThat(journal.timeline(client,20)).filteredOn(e->e.stage().equals("FILL"))
                .extracting(DecisionJournal.Event::price).usingComparatorForType(BigDecimal::compareTo,BigDecimal.class)
                .containsExactlyInAnyOrder(BigDecimal.valueOf(98),BigDecimal.valueOf(99));
        verify(gateway,never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false,true})
    void scheduledRecoveryRepairsAMissingLocalEntryFromTheExactAcknowledgedId(boolean conflict) {
        order.markSubmitted(Instant.now(),conflict ? "different-id" : ord);
        var pendingOrders = mock(com.example.quant.order.PendingOrderService.class);
        when(pendingOrders.allOrders()).thenReturn(List.of(order));
        var service = mock(OkxCurrentOrderService.class);
        when(service.hasCredentials()).thenReturn(true);
        when(service.fills(symbol,ord)).thenReturn(List.of(
                new OkxCurrentOrderService.Fill("ack-late","buy","long",BigDecimal.valueOf(100),BigDecimal.valueOf(5),
                        BigDecimal.ZERO,"USDT",BigDecimal.ZERO,Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS))));
        var sync = new OkxCurrentOrderSyncService(service,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        var lifecycles = mock(com.example.quant.agent.lifecycle.AutoTradeLifecycleService.class);
        var task = new com.example.quant.task.AutoTradeRecoveryTask(pendingOrders,
                mock(com.example.quant.agent.budget.AutoTradeBudgetService.class),new AgentProperties(),
                adapter(),lifecycles,null,sync);
        var result = task.runOnceForOwner(owner);
        task.runOnceForOwner(owner);
        assertThat(order.status()).isEqualTo(com.example.quant.order.OrderStatus.SUBMITTED);
        assertThat(order.externalOrderId()).isEqualTo(conflict ? "different-id" : ord);
        verify(lifecycles,times(2)).runOnce(any());
        verify(gateway,never()).placeOrder(any());
        verify(gateway,never()).setLeverage(any());
        if (conflict) {
            assertThat(result.attentionRequired()).isPositive();
            assertThat(orders.findByPendingOrderIdOrderByCreatedAtAsc(order.id().toString())).isEmpty();
            verify(service,never()).fills(any(),any());
        } else {
            assertThat(result.attentionRequired()).isZero();
            assertThat(orders.findByPendingOrderIdOrderByCreatedAtAsc(order.id().toString())).singleElement()
                    .satisfies(e -> assertThat(e.getOkxOrdId()).isEqualTo(ord));
            assertThat(ledger.fillsForPendingOrder(owner,order.id().toString())).singleElement()
                    .satisfies(f -> assertThat(f.getTradeId()).isEqualTo("ack-late"));
            verify(gateway,times(1)).queryOrderHistory(any());
        }
    }

    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"", "0", "garbled", "0.5"})
    void rejectedWsBeforeValidatingSizeCannotDirtyCheckAnIncompleteFillIntoStorage(String sz) {
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                BigDecimal.valueOf(5), BigDecimal.valueOf(100),false,client,ord));
        var event = json.createObjectNode().put("ordId",ord).put("clOrdId",client).put("instId",symbol)
                .put("state","partially_filled").put("uTime",System.currentTimeMillis()).put("sz",sz)
                .put("accFillSz","1").put("side","buy").put("posSide","long");
        var ws = new OkxOrderEventService(orders,ledger);
        ws.configureExchangeMode(settings);
        new org.springframework.transaction.support.TransactionTemplate(transactions)
                .executeWithoutResult(tx -> assertThat(ws.apply(event)).isFalse());
        assertThat(fills.hasUnverifiedFills(owner,"DEMO")).isFalse();
    }

    @Test void zeroFillCancellationConfirmsNoRemainingUnverifiedExecution() {
        var size = BigDecimal.valueOf(5);
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                size, BigDecimal.valueOf(100),false,client,ord));
        db.update("UPDATE trade_order SET fill_facts_pending=TRUE WHERE user_name=?",owner);
        var current = mock(OkxCurrentOrderService.class);
        when(current.hasCredentials()).thenReturn(true);
        when(current.orderDetail(symbol,ord,client)).thenReturn(
                new OkxCurrentOrderService.OrderDetail(ord,client,"canceled",size,BigDecimal.ZERO,null,Instant.now()));
        var sync = new OkxCurrentOrderSyncService(current,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        sync.syncOnce();
        assertThat(fills.hasUnverifiedFills(owner,"DEMO")).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"valid","late","client","side","reduce","size","instrument","position"})
    void recoverLegacyNetOnlyFromMatchingExchangeOrderFacts(String scenario) {
        var size = BigDecimal.valueOf(5);
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                size, BigDecimal.valueOf(100),false,client,ord));
        var saved = orders.findFirstByUserNameAndOkxOrdIdAndExchangeMode(owner,ord,"DEMO").orElseThrow();
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var first = new OkxCurrentOrderService.Fill("legacyNet","buy","net",BigDecimal.valueOf(100),
                BigDecimal.ONE,new BigDecimal("-0.02"),"USDT",BigDecimal.ZERO,now.minusSeconds(10));
        var last = new OkxCurrentOrderService.Fill("freshNet","buy","net",BigDecimal.valueOf(100),
                BigDecimal.valueOf(4),new BigDecimal("-0.08"),"USDT",BigDecimal.ZERO,now);
        ledger.record(saved,first);
        db.update("UPDATE trade_fill SET exchange_fill_time=NULL,journal_pending=NULL WHERE user_name=?",owner);
        boolean late = "late".equals(scenario);
        saved.setStatus(late ? "FILLED" : "PARTIALLY_FILLED");
        saved.setFilledSize(late ? size : BigDecimal.ONE);
        saved.setFillFactsPending(late);
        orders.saveAndFlush(saved);
        var raw = json.createObjectNode().put("instId",symbol).put("clOrdId",client).put("ordId",ord)
                .put("state","filled").put("side","buy").put("posSide","net").put("reduceOnly",false)
                .put("sz","5").put("accFillSz","5").put("uTime",now.toEpochMilli());
        switch(scenario) {
            case "client" -> raw.put("clOrdId","another");
            case "side" -> raw.put("side","sell");
            case "reduce" -> raw.put("reduceOnly",true);
            case "size" -> raw.put("sz","6");
            case "instrument" -> raw.put("instId","ETH-USDT-SWAP");
            case "position" -> raw.put("posSide","short");
        }
        var current = mock(OkxCurrentOrderService.class);
        when(current.hasCredentials()).thenReturn(true);
        when(current.orderDetail(symbol,ord,client)).thenReturn(OkxCurrentOrderService.orderDetail(raw));
        when(current.fills(symbol,ord)).thenReturn(List.of(first,last));
        var sync = new OkxCurrentOrderSyncService(current,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        sync.syncOnce();
        sync.syncOnce();
        var latest = orders.findById(saved.getId()).orElseThrow();
        assertThat(latest.getSize()).isEqualByComparingTo(size);
        boolean valid = late || "valid".equals(scenario);
        assertThat(latest.getPosSide()).isEqualTo(valid ? "net" : "long");
        assertThat(latest.isFillFactsPending()).isEqualTo(!valid);
        var rows = ledger.fillsForPendingOrder(owner,order.id().toString());
        assertThat(rows).hasSize(valid ? 2 : 1);
        if (valid) assertThat(rows).allSatisfy(row -> assertThat(row.getExecutionTime()).isNotNull());
    }

    @Test void verifiedLegacyPartialFillRecoversOnlyExchangeTimestampAfterFullMatch() {
        var size = BigDecimal.valueOf(5);
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                size, BigDecimal.valueOf(100),false,client,ord));
        var saved = orders.findFirstByUserNameAndOkxOrdIdAndExchangeMode(owner,ord,"DEMO").orElseThrow();
        var t = Instant.parse("2026-08-15T07:33:09.171Z");
        var first = new OkxCurrentOrderService.Fill("early","buy","long",BigDecimal.valueOf(100),
                BigDecimal.ONE,new BigDecimal("-0.02"),"USDT",BigDecimal.ZERO,t);
        var last = new OkxCurrentOrderService.Fill("late","buy","long",BigDecimal.valueOf(100),
                BigDecimal.valueOf(4),new BigDecimal("-0.08"),"USDT",BigDecimal.ZERO,t.plusSeconds(1));
        saved.setFilledSize(size);
        ledger.record(saved,first);
        ledger.record(saved,last);
        db.update("UPDATE trade_fill SET exchange_fill_time=NULL,journal_pending=NULL WHERE user_name=? AND trade_id='early'",owner);
        var mismatch = new OkxCurrentOrderService.Fill("late","buy","long",BigDecimal.valueOf(100),
                BigDecimal.valueOf(4),new BigDecimal("-0.09"),"USDT",BigDecimal.ZERO,t.plusSeconds(1));
        assertThat(ledger.confirmed(saved,List.of(first,mismatch))).isFalse();
        assertThat(db.queryForObject("SELECT exchange_fill_time FROM trade_fill WHERE user_name=? AND trade_id='early'",
                java.sql.Timestamp.class,owner)).isNull();
        assertThat(ledger.confirmed(saved,List.of(first,last))).isTrue();
        assertThat(db.queryForObject("SELECT exchange_fill_time FROM trade_fill WHERE user_name=? AND trade_id='early'",
                java.sql.Timestamp.class,owner).toInstant()).isEqualTo(t);
        assertThat(db.queryForObject("SELECT journal_pending FROM trade_fill WHERE user_name=? AND trade_id='early'",
                Boolean.class,owner)).isNull();
        var wrong = new OkxCurrentOrderService.Fill("early","buy","long",BigDecimal.valueOf(100),
                BigDecimal.ONE,new BigDecimal("-0.02"),"USDT",BigDecimal.ZERO,t.plusMillis(100));
        assertThat(ledger.confirmed(saved,List.of(wrong,last))).isFalse();
    }

    @Test void missingWsFactsBlockRiskUntilTheSameTradeIsRecoveredByRest() {
        var size = BigDecimal.valueOf(5);
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload(
                "ENTRY","buy","long","limit",size,BigDecimal.valueOf(100),false,client,ord));
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var time = now.minusSeconds(1500);
        var event = json.createObjectNode().put("ordId",ord).put("clOrdId",client).put("instId",symbol)
                .put("state","filled").put("uTime",now.toEpochMilli()).put("sz","5").put("accFillSz","5")
                .put("fillPx","100").put("fillSz","5").put("fillPnl","0").put("fillFeeCcy","USDT")
                .put("side","buy").put("posSide","long").put("tradeId","same");
        var ws = new OkxOrderEventService(orders,ledger);
        ws.configureExchangeMode(settings);
        assertThat(ws.apply(event)).isTrue();
        var risk = new com.example.quant.agent.platform.AccountDayRisk(fills,bills,closes,fixed,claims,pending,
                fixedFills,s -> null,orders);
        var day = java.time.LocalDate.ofInstant(time,com.example.quant.common.TradingDayResolver.BUSINESS_ZONE);
        assertThat(ledger.fillsForPendingOrder(owner,order.id().toString())).isEmpty();
        assertThatThrownBy(() -> risk.read(owner,"DEMO",day,null)).hasMessage("ACCOUNT_FILLS_UNVERIFIED");
        var current = mock(OkxCurrentOrderService.class);
        when(current.hasCredentials()).thenReturn(true);
        when(current.orderDetail(symbol,ord,client)).thenReturn(
                new OkxCurrentOrderService.OrderDetail(ord,client,"filled",size,size,BigDecimal.valueOf(100),now));
        when(current.fills(symbol,ord)).thenReturn(List.of(new OkxCurrentOrderService.Fill(
                "same","buy","long",BigDecimal.valueOf(100),size,null,"USDT",BigDecimal.ZERO,null)));
        var sync = new OkxCurrentOrderSyncService(current,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        sync.syncOnce();
        assertThatThrownBy(() -> risk.read(owner,"DEMO",day,null)).hasMessage("ACCOUNT_FILLS_UNVERIFIED");
        when(current.fills(symbol,ord)).thenReturn(List.of(new OkxCurrentOrderService.Fill(
                "same","buy","long",BigDecimal.valueOf(100),size,new BigDecimal("-0.08"),"USDT",BigDecimal.ZERO,time)));
        sync.syncOnce();
        assertThat(ledger.fillsForPendingOrder(owner,order.id().toString())).singleElement().satisfies(f -> {
            assertThat(f.getFillTime()).isEqualTo(time);
            assertThat(f.getFee()).isEqualByComparingTo("-0.08");
        });
        assertThat(risk.read(owner,"DEMO",day,null).realized()).isEqualByComparingTo("-0.08");
    }

    @Test void earlyEntryAndProtectionAreLinkedAcrossTheBudgetNetProfitAndJournalAfterRestart() {
        var now = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var key = order.id().toString();
        var child = "child-" + ord;
        var stop = new BigDecimal("95");
        var size = new BigDecimal("5");
        var fee = new BigDecimal("-0.2");
        var item = new OkxCurrentOrderService(gateway).orderHistory(symbol,ord,client);
        var confirmed = new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                size,BigDecimal.valueOf(100),false,client,ord);
        records.recordRecovered(order,confirmed,item);
        records.recordSubmitted(order,new TradeOrderRecordService.OrderRecordPayload("REDUCE_ONLY","sell","long","market",
                size,BigDecimal.ZERO,true,null,child));
        db.update("UPDATE trade_order SET pending_order_id=NULL, trade_plan_id=NULL WHERE user_name=?",owner);
        var early = orders.findFirstByUserNameAndOkxOrdIdAndExchangeMode(owner,ord,"DEMO").orElseThrow();
        var exit = orders.findFirstByUserNameAndOkxOrdIdAndExchangeMode(owner,child,"DEMO").orElseThrow();
        var first = new OkxCurrentOrderService.Fill("t1","buy","long",BigDecimal.valueOf(100),
                size,fee,"USDT",BigDecimal.ZERO,now);
        ledger.record(early,first);
        ledger.record(exit,new OkxCurrentOrderService.Fill("t2","sell","long",BigDecimal.valueOf(94),
                size,fee,"USDT",BigDecimal.valueOf(-3),now.plusMillis(700)));
        try (var relay = new FillJournalRelay(db,journal,settings)) {
            ReflectionTestUtils.invokeMethod(relay,"drain"); // still unlinked
        }
        assertThat(adapter().recoverUnknownSubmitStatus(order).submitted()).isTrue();
        exit.setOrderRole("STOP_LOSS");
        exit.setParentAlgoId("parent");
        exit.setPendingOrderId(key);
        exit.setProtectionTriggerPrice(stop);
        orders.saveAndFlush(exit);
        var close = new com.example.quant.account.ClosePositionRecordEntity();
        close.setUserName(owner);
        close.setExchangeMode("DEMO");
        close.setInstId(symbol);
        close.setPendingOrderId(key);
        close.setFundingFee(new BigDecimal("-0.1"));
        close.setSize(size);
        close.setStatus("CLOSED");
        close.setPnlCompleteness("COMPLETE");
        close.setSource("AUTO");
        close.setCreatedAt(now);
        close.setUpdatedAt(now.plusMillis(800));
        closes.saveAndFlush(close);
        var settled = new com.example.quant.agent.execution.SettledProfitService(fixed,closes,fills);
        var pnl = new com.example.quant.ledger.LedgerPnlService(fills,bills);
        ReflectionTestUtils.setField(settled,"exchangeMode","DEMO");
        ReflectionTestUtils.setField(pnl,"exchangeMode","DEMO");
        var day = new com.example.quant.agent.platform.AccountDayRisk(fills,bills,closes,fixed,claims,pending,
                fixedFills,s -> null,orders);
        assertThat(ledger.fillsForPendingOrder(owner,key)).hasSize(2)
                .allSatisfy(raw -> assertThat(raw.getPendingOrderId()).isNull());
        assertThat(fills.findByPendingOrderId(key)).hasSize(2);
        assertThat(pnl.summary(owner,true).dataQuality()).isEqualTo("ACCOUNT_FILLS_UNVERIFIED");
        var current = mock(OkxCurrentOrderService.class);
        when(current.hasCredentials()).thenReturn(true);
        when(current.fills(symbol,ord)).thenReturn(List.of(first));
        var sync = new OkxCurrentOrderSyncService(current,orders);
        sync.configureFillLedger(ledger);
        ReflectionTestUtils.setField(sync,"tradingMode",settings.mode());
        sync.syncOnce();
        assertThat(pnl.summary(owner,true).netRealizedPnl()).isEqualByComparingTo("-3.4");
        assertThat(settled.summary().totalNetUsdt()).isEqualByComparingTo("-3.5");
        assertThat(day.read(owner,"DEMO",java.time.LocalDate.ofInstant(now,
                com.example.quant.common.TradingDayResolver.BUSINESS_ZONE),null).realized()).isEqualByComparingTo("-3.5");
        try (var relay = new FillJournalRelay(db,journal,settings)) {
            ReflectionTestUtils.invokeMethod(relay,"drain");
            ReflectionTestUtils.invokeMethod(relay,"drain");
            assertThat(relay.pending()).isFalse();
        }
        var facts = journal.timeline(client,20).stream().filter(e -> "FILL".equals(e.stage())).toList();
        assertThat(facts).hasSize(2).allSatisfy(e -> assertThat(e.facts().path("pendingId").asText()).isEqualTo(key));
        assertThat(facts).filteredOn(e -> "STOP_LOSS".equals(e.facts().path("level").asText()))
                .singleElement().satisfies(e -> assertThat(e.facts().path("expectedPrice").decimalValue()).isEqualByComparingTo(stop));
        assertThat(journal.search(null,symbol,"FILL",null,30)).hasSize(2);
    }

    @Test void orderAndFillDiscoveredBeforeThePendingLinkAreRecoveredWithoutChangingRawFill() {
        var item = new OkxCurrentOrderService(gateway).orderHistory(symbol,ord,client);
        assertThat(item.ordId()).isEqualTo(ord);
        assertThat(new OkxCurrentOrderService(gateway).orderHistory(symbol,ord,"foreign")).isNull();
        var confirmed = new TradeOrderRecordService.OrderRecordPayload("ENTRY","buy","long","limit",
                BigDecimal.valueOf(5),BigDecimal.valueOf(100),false,client,ord);
        records.recordRecovered(order,confirmed,item);
        db.update("UPDATE trade_order SET pending_order_id=NULL, trade_plan_id=NULL WHERE cl_ord_id=?",client);
        var unlinked = orders.findFirstByUserNameAndClOrdIdAndExchangeMode(owner,client,"DEMO").orElseThrow();
        ledger.record(unlinked,new OkxCurrentOrderService.Fill("early","buy","long",BigDecimal.valueOf(97),
                BigDecimal.valueOf(5),BigDecimal.ZERO,"USDT",BigDecimal.ZERO,Instant.now()));
        assertThat(adapter().recoverUnknownSubmitStatus(order).submitted()).isTrue();
        records.recordSubmitted(order,confirmed);
        assertThat(orders.findByPendingOrderIdOrderByCreatedAtAsc(order.id().toString())).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo("FILLED"));
        assertThat(ledger.fillsForPendingOrder(owner,order.id().toString())).singleElement().satisfies(f -> {
            assertThat(f.getTradeId()).isEqualTo("early");
            assertThat(f.getPendingOrderId()).isNull();
        });
        assertThat(ledger.fillsForPendingOrder("foreign",order.id().toString())).isEmpty();
    }
}

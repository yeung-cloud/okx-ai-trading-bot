package com.example.quant.research.shadow;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.replay.MarketCandle1mEntity;
import com.example.quant.replay.MarketCandle1mRepository;
import com.example.quant.research.shadow.flow.FlowSnapshot;
import com.example.quant.research.shadow.flow.ShadowFlowService;
import com.example.quant.latency.ExecutionPulse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShadowJournalTest {
    private final Instant start = Instant.parse("2026-12-01T00:00:15.999888777Z");
    private final String symbol = "ETH-USDT-SWAP";
    private final AtomicReference<Instant> now = new AtomicReference<>(start.plusSeconds(2));
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ShadowFlowService flow = mock(ShadowFlowService.class);
    private final MarketCandle1mRepository candles = mock(MarketCandle1mRepository.class);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final TradingProperties props = new TradingProperties(TradingMode.DEMO,true,60,false);
    private JdbcTemplate db;
    private ShadowRepository store;
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };

    @BeforeEach void prepare() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;IGNORECASE=TRUE");
        for (String script : List.of("V87__decision_journal","V94__shadow_journal")) {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/"+script+".sql")).execute(ds);
        }
        db = new JdbcTemplate(ds);
        store = new ShadowRepository(db,mapper,props);
        when(flow.snapshot(anyString(),any())).thenAnswer(call ->
                FlowSnapshot.unavailable(call.getArgument(0),call.getArgument(1),"DEMO","MISSING"));
        when(flow.current()).thenReturn(Map.of());
    }

    private void event(long id,String owner,String venue,Instant at) {
        db.update("""
                insert into quant_decision_event(id,owner_name,venue,decision_id,inst_id,direction,stage,
                 reference_price,rule_version,observed_at,facts)
                values(?,?,?,?,?,'SHORT','REJECTED',101,'risk-v1',?,?)
                """,id,owner,venue,"d"+id,symbol,Timestamp.from(at.plusSeconds(1)),
                "{\"signal\":{\"price\":100,\"regime\":\"TREND\",\"at\":\""+at+"\"}}");
    }

    private ShadowWorker runner(boolean enabled) {
        return new ShadowWorker(store,candles,flow,pulse,enabled,true,clock);
    }

    @Test void calibrationComputationAndPersistenceMetricsAreScopedToTheDecisionOwner() {
        event(1,"Alice","DEMO",start);
        try (var meter = new com.example.quant.latency.ExecutionTelemetry(pulse,props,
                mock(com.example.quant.latency.TimingStore.class)); var worker=runner(true)) {
            worker.drain();
            assertThat(meter.snapshot("Alice",null).phases()).containsKeys(
                    "shadow_training","shadow_compute","shadow_record");
            assertThat(meter.snapshot("alice",null).phases()).doesNotContainKeys(
                    "shadow_training","shadow_compute","shadow_record");
        }
    }

    @Test void aSilentWorkerCannotKeepReportingHealthyAfterTheLastCompletedPass() {
        try (var worker = runner(true)) {
            worker.drain();
            assertThat(worker.status()).isEqualTo("ACTIVE");
            now.set(now.get().plusSeconds(10));
            assertThat(worker.status()).isEqualTo("DEGRADED");
            worker.drain();
            assertThat(worker.status()).isEqualTo("ACTIVE");
        }
    }

    @Test void backlogIsMeasuredFromOutstandingRowsAfterEachBatchAndExcludesTheOtherTerminal() {
        for (int i=1; i<=51; i++) event(i, "Alice", "DEMO", start);
        event(52, "Alice", "LIVE", start);
        var queue = new AtomicReference<Integer>();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void queue(String name, int active, int size, int capacity) {
                if ("shadow_backlog".equals(name)) {
                    assertThat(capacity).isZero();
                    queue.set(size);
                }
            }
        });
        try (var worker=runner(true)) {
            worker.drain();
            assertThat(queue.get()).isEqualTo(3);
            worker.drain();
            assertThat(queue.get()).isZero();
            assertThat(db.queryForObject("select count(*) from quant_shadow_journal",Integer.class)).isEqualTo(51);
        }
    }

    @Test void brokenSideCannotHideOtherMatureOutcomesFromDashboard() throws Exception {
        observed(1,start,start.plusSeconds(2000),50);
        observed(2,start,start.plusSeconds(2000),60);
        var json=mapper.readTree(db.queryForObject("select prediction_json from quant_shadow_journal where event_id=2",String.class));
        ((com.fasterxml.jackson.databind.node.ObjectNode)json.path("edge")).putNull("longSide");
        db.update("update quant_shadow_journal set prediction_json=? where event_id=2",json.toString());
        now.set(start.plusSeconds(2100));
        try (var worker=runner(true)) {
            var controller=new ShadowController(store,worker,flow,ids -> Map.of(),clock);
            AuthUserContext.runAs("Alice",() -> {
                var data=controller.shadow(symbol,null,10);
                assertThat(data.status()).isEqualTo("DEGRADED");
                assertThat(data.rows()).hasSize(1);
            });
        }
    }

    @Test void marketPollingRequiresIdentityAndDoesNotReadHistoryOrReports() {
        var history = mock(ShadowRepository.class);
        when(history.venue()).thenReturn("DEMO");
        var market = com.example.quant.research.shadow.flow.FlowSnapshot.unavailable(symbol,start,"DEMO","MISSING");
        when(flow.current()).thenReturn(Map.of(symbol,market));
        try (var worker=runner(true)) {
            var controller = new ShadowController(history,worker,flow,ids -> { throw new AssertionError("report query"); },clock);
            assertThatThrownBy(() -> controller.markets(null)).isInstanceOf(ResponseStatusException.class);
            AuthUserContext.runAs("Alice",() -> {
                var result = controller.markets(null);
                assertThat(result.rows()).isEmpty();
                assertThat(result.markets()).containsExactly(market);
                assertThat(result.ordersEnabled()).isFalse();
            });
            verify(history,never()).recent(any(),any(),any(),anyInt());
        }
    }

    @Test void prematureAndConflictingOutcomesCannotEnterTheColdModel() throws Exception {
        for (int i=1;i<=3;i++) observed(i,start,start.plusSeconds(2000),100);
        var early = new ShadowAnalysis.Label(30,"AVAILABLE",start.plusSeconds(300),50d);
        var a = new ShadowAnalysis.Label(30,"AVAILABLE",start.plusSeconds(1800),75d);
        var b = new ShadowAnalysis.Label(30,"AVAILABLE",start.plusSeconds(1800),-75d);
        db.update("update quant_shadow_journal set labels_json=? where event_id=1",mapper.writeValueAsString(List.of(early)));
        db.update("update quant_shadow_journal set labels_json=? where event_id=2",mapper.writeValueAsString(List.of(a,b)));
        assertThat(store.training("Alice",symbol,null,start.plusSeconds(2400)))
                .extracting(r -> r.input().eventId()).containsExactly(3L);
    }

    @Test void pendingRowsAreImmutableCanRestartAndNeverCrossOwnerOrVenue() {
        event(1,"Alice","DEMO",start);
        event(2,"Alice","LIVE",start);
        event(3,"Bob","DEMO",start);
        try (var worker=runner(true)) {
            worker.drain();
            var frozen = db.queryForObject("select prediction_json from quant_shadow_journal where event_id=1",String.class);
            assertThat(frozen).contains("NO_OBSERVATIONS");
            now.set(start.plusSeconds(90));
            worker.drain();
            assertThat(db.queryForObject("select prediction_json from quant_shadow_journal where event_id=1",String.class)).isEqualTo(frozen);
            assertThat(store.recent("alice",null,null,5)).isEmpty();
            assertThat(store.recent("Alice",null,"D1",5)).isEmpty();
            assertThat(store.recent("Alice",null,"d3",5)).isEmpty();
            assertThat(store.recent("Alice",null,null,5)).hasSize(1);
            assertThat(db.queryForObject("select count(*) from quant_shadow_journal",Integer.class)).isEqualTo(2);
            verifyNoInteractions(candles);
        }
        try (var restarted=runner(true)) {
            restarted.drain();
            var row=store.recent("Alice",symbol,null,2).get(0);
            assertThat(row.input().asOf()).isEqualTo(start);
            assertThat(row.input().reference()).isEqualTo(100);
            assertThat(row.input().programSide()).isEqualTo("SHORT");
            assertThat(row.labels()).isEmpty();
            assertThat(row.prediction().generatedAt()).isEqualTo(start.plusSeconds(2));
        }
    }

    private List<MarketCandle1mEntity> bars() {
        var list = new ArrayList<MarketCandle1mEntity>();
        for (int i=0;i<60;i++) {
            var c = new MarketCandle1mEntity();
            c.setSymbol(symbol);
            c.setOpenTime(start.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(60L*i));
            c.setOpenPrice(BigDecimal.valueOf(100)); c.setHighPrice(BigDecimal.valueOf(105)); c.setLowPrice(BigDecimal.valueOf(95));
            c.setClosePrice(BigDecimal.valueOf(102)); c.setVolume(BigDecimal.TEN); c.setQuoteVolume(BigDecimal.valueOf(1020));
            c.setCreatedAt(c.getOpenTime().plusSeconds(61)); c.setValueAvailableAt(c.getCreatedAt()); c.setConfirmed(true);
            list.add(c);
        }
        return list;
    }

    @Test void labelsUseOnlyCompleteKnownClosesAndNoLateOrForgedOpinionCanBeScored() throws Exception {
        event(1,"Alice","DEMO",start);
        var bars = bars();
        bars.get(45).setValueAvailableAt(start.plusSeconds(3601));
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(symbol),any(),any())).thenReturn(bars);
        var valid = mapper.readTree("""
                {"asOf":"%s","generatedAt":"%s","symbol":"%s","stage":"REJECTED","programDirection":"SHORT",
                 "mode":"AI","ruleVersion":"risk-v1","ai":{"status":"VALID","direction":"LONG","dissent":true,"counterargument":"evidence"}}
                """.formatted(start,start.plusSeconds(31),symbol));
        try (var worker = runner(true)) {
            var service = new ShadowController(store,worker,flow,ids -> Map.of(1L,valid),clock);
            worker.drain();
            assertThatThrownBy(() -> service.shadow(null,null,10)).isInstanceOf(ResponseStatusException.class);
            now.set(start.plusSeconds(1801)); worker.drain();
            AuthUserContext.runAs("Alice",() -> {
                var v = service.shadow(symbol,"d1",10);
                assertThat(v.ordersEnabled()).isFalse();
                var row = v.rows().get(0);
                assertThat(row.comparisons()).extracting(ShadowAnalysis.Comparison::status)
                        .containsExactly("AVAILABLE","AVAILABLE","PENDING");
                assertThat(row.comparisons().get(1).moveBps()).isEqualTo(200.0);
                assertThat(row.comparisons().get(1).programBps()).isEqualTo(-212.0);
                assertThat(row.comparisons().get(1).aiBps()).isEqualTo(188.0);
                assertThat(row.comparisons().get(1).mathBps()).isNull();
                assertThat(v.summary().paired()).isZero();
                assertThat(v.summary().avoidedLosses()).isEqualTo(1);
                assertThat(v.summary().disagreements()).isEqualTo(1);
            });
            now.set(start.plusSeconds(3603)); worker.drain();
            ((com.fasterxml.jackson.databind.node.ObjectNode)valid).put("generatedAt",start.plusSeconds(61).toString());
            AuthUserContext.runAs("Alice",() -> {
                var v = service.shadow(null,null,10);
                assertThat(v.summary().aiScored()).isZero();
                assertThat(v.rows().get(0).comparisons().get(2).status()).isEqualTo("MISSING");
                ((com.fasterxml.jackson.databind.node.ObjectNode)valid).put("asOf",start.plusMillis(1).toString());
                assertThat(service.shadow(null,null,10).rows().get(0).ai().status()).isEqualTo("UNAVAILABLE");
            });
        }
    }

    private void observed(long id,Instant at,Instant learned,double move) {
        var event = new com.example.quant.agent.journal.DecisionJournal.Event(id,"d"+id,null,null,symbol,
                "SHORT","PREPARED",null,BigDecimal.valueOf(100),"risk-v1",at,mapper.createObjectNode());
        var input = new ShadowAnalysis.Input(id,"d"+id,symbol,"PREPARED","SHORT","TREND",at,100,
                FlowSnapshot.unavailable(symbol,at,"DEMO","MISSING"));
        store.record(new ShadowRepository.Candidate("Alice",event),input,
                ShadowAnalysis.predict(ShadowAnalysis.model(),input,at),at);
        var saved = store.recent("Alice",symbol,"d"+id,1).get(0);
        store.complete(saved,List.of(new ShadowAnalysis.Label(30,"AVAILABLE",at.plusSeconds(1800),move)),null,learned);
    }

    @Test void delayedOlderLabelCannotReplaceAnAlreadyUsedOutcomeAfterRestart() {
        var t = start.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        observed(15,t.plusSeconds(300),t.plusSeconds(2160),-100);
        var rejected = new java.util.concurrent.atomic.AtomicInteger();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) {
                if ("shadow_label_out_of_order".equals(code)) rejected.incrementAndGet();
            }
        });
        try (var live=runner(true)) {
            event(16,"Alice","DEMO",t.plusSeconds(2220));
            now.set(t.plusSeconds(2223));
            live.drain();
            observed(14,t,t.plusSeconds(2400),100);
            event(17,"Alice","DEMO",t.plusSeconds(2460));
            now.set(t.plusSeconds(2463));
            live.drain();
        }
        var hot = store.recent("Alice",symbol,"d17",1).get(0).prediction().forecast();
        assertThat(hot.samples()).isOne();
        assertThat(hot.meanDownBps()).isEqualTo(-100);
        try (var cold=runner(true)) {
            event(18,"Alice","DEMO",t.plusSeconds(2460));
            cold.drain();
        }
        var restart = store.recent("Alice",symbol,"d18",1).get(0).prediction().forecast();
        assertThat(restart).isEqualTo(hot);
        assertThat(rejected.get()).isEqualTo(2);
        assertThat(store.training("Alice",symbol,null,t.plusSeconds(2160))).isEmpty();
        assertThat(store.training("Bob",symbol,null,now.get())).isEmpty();
    }

    @Test void malformedPagesCannotStarveGoodOutcomesAndReadsRemainUsable() {
        for (int i=1;i<=50;i++) observed(i,start,start.plusSeconds(2000),100);
        db.update("update quant_shadow_journal set labels_json='not-json',due_at=? where event_id<50",
                Timestamp.from(start.plusSeconds(901)));
        db.update("update quant_shadow_journal set labels_json='[]',learned_at=null,due_at=? where event_id=50",
                Timestamp.from(start.plusSeconds(902)));
        now.set(start.plusSeconds(3700));
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(symbol),any(),any())).thenReturn(bars());
        try (var worker=runner(true)) {
            worker.drain();
            assertThat(worker.status()).isEqualTo("DEGRADED");
            worker.drain();
            assertThat(store.recent("Alice",symbol,null,2)).singleElement().satisfies(row -> {
                assertThat(row.input().eventId()).isEqualTo(50);
                assertThat(row.labels()).hasSize(3);
            });
            assertThat(store.training("Alice",symbol,null,now.get().plusSeconds(1))).hasSize(1);
        }
    }

    @Test void cannotBackdateAPriceFromManualConfirmationIntoEarlierSignal() {
        event(1,"Alice","DEMO",start);
        db.update("update quant_decision_event set stage='PREPARED',facts=? where id=1",
                "{\"signal\":{\"price\":null,\"at\":\""+start+"\"}}");
        event(2,"Alice","DEMO",start);
        db.update("update quant_decision_event set stage='HOLD_REVIEW',facts=? where id=2",
                "{\"pnlR\":-1,\"at\":\""+start+"\"}");
        try (var worker=runner(true)) {
            worker.drain();
            assertThat(store.recent("Alice",symbol,null,10)).singleElement().satisfies(row -> {
                assertThat(row.input().stage()).isEqualTo("HOLD_REVIEW");
                assertThat(row.input().reference()).isEqualTo(101);
            });
        }
    }

    @Test void disabledOrUnavailableDoesNotConsumeOrAlterDecisionsAndFailedJobsCanBeRetried() {
        event(1,"Alice","DEMO",start);
        try (var worker=runner(false)) {
            worker.drain();
            assertThat(worker.status()).isEqualTo("DISABLED");
            verifyNoInteractions(candles,flow);
        }
        try (var worker=runner(true)) {
            db.execute("alter table quant_shadow_journal rename to broken_shadow");
            worker.drain();
            assertThat(worker.status()).isEqualTo("DEGRADED");
            db.execute("alter table broken_shadow rename to quant_shadow_journal");
            worker.drain();
            assertThat(store.recent("Alice",null,null,10)).hasSize(1);
            assertThat(db.queryForObject("select stage from quant_decision_event where id=1",String.class)).isEqualTo("REJECTED");
        }
    }
}

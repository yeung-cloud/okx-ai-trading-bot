package com.example.quant.latency;

import static org.assertj.core.api.Assertions.assertThat;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.realtime.event.MarketEvent;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ExecutionTelemetryTest {
    private static final TradingProperties DEMO = new TradingProperties(TradingMode.DEMO, true, 60, false);

    private static JdbcTemplate db() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;IGNORECASE=TRUE");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V95__execution_timing.sql")).execute(ds);
        return new JdbcTemplate(ds);
    }

    @Test void localDrillsCannotMoveObservedPercentilesOrInflateVenueRiskRejections() {
        for (var mode : List.of(TradingMode.DEMO, TradingMode.LIVE)) {
            var bus = new ExecutionPulse();
            var settings = new TradingProperties(mode,true,60,false);
            try (var meter = new ExecutionTelemetry(bus,settings,
                    new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),settings))) {
                for (boolean paper : List.of(false,true)) {
                    try (var scope=bus.begin(null,"alice",1L,"ETH-USDT-SWAP",false)) {
                        if (paper) ExecutionSpan.paper();
                        ExecutionSpan.stage("strategy", paper ? 950_000_000L : 2_000_000L);
                        ExecutionSpan.finish("REJECTED","ENTRY_EXISTING_POSITION");
                    }
                    // No signal or recording. The span still contributes to the right phase window.
                    try (var scope=bus.begin(null,"alice",2L,"ETH-USDT-SWAP",true)) {
                        if (paper) ExecutionSpan.paper();
                        ExecutionSpan.stage("features",paper ? 500_000_000L : 3_000_000L);
                    }
                }
                var snapshot=meter.snapshot("alice",null);
                var view=meter.report(snapshot,"READY","ACTIVE",snapshot.traces());
                assertThat(view.source()).isEqualTo(mode.name());
                assertThat(view.traces()).extracting(ExecutionTelemetry.Trace::source)
                        .containsExactlyInAnyOrder(mode.name(),"SIMULATED");
                assertThat(view.phases().get("strategy").p95()).isEqualTo(2.0);
                assertThat(view.phases().get("features").p95()).isEqualTo(3.0);
                assertThat(view.phases().get("protection").count()).isOne();
                assertThat(view.counters()).containsEntry("risk_rejected",1L);
                assertThat(view.simulation().phases().get("strategy").p95()).isEqualTo(950.0);
                assertThat(view.simulation().phases().get("features").p95()).isEqualTo(500.0);
                assertThat(view.simulation().phases().get("protection").count()).isOne();
                assertThat(view.simulation().counters()).containsEntry("risk_rejected",1L);
                assertThat(meter.snapshot("bob",null).simulation()).isNull();
            }
        }
    }

    @Test void paperOnlyIsNeverLabelledAsAnExchangeMeasurement() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            try (var scope = bus.begin(null,"alice",1L,"ETH-USDT-SWAP",false)) {
                ExecutionSpan.paper();
                ExecutionSpan.stage("strategy",27_000_000L);
                ExecutionSpan.finish("SIMULATED", null);
            }
            bus.measureFor("alice","ai_research",33_000_000L);
            bus.countFor("alice","ai_research_timeout");
            var snapshot = meter.snapshot("alice",null);
            assertThat(snapshot.counters()).containsEntry("ai_research_timeout",1L);
            assertThat(snapshot.phases().get("ai_research").p95()).isEqualTo(33.0);
            assertThat(snapshot.source()).isEqualTo("SIMULATED");
            assertThat(snapshot.venue()).isEqualTo("DEMO");
            assertThat(snapshot.phases().get("strategy").p95()).isEqualTo(27.0);
            assertThat(meter.snapshot("bob",null).phases()).doesNotContainKey("strategy");
        }
    }

    @Test void priceDeviationIsARejectedQuoteNotProofOfADelayLoss() {
        var bus=new ExecutionPulse();
        try (var meter=new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            try (var scope=bus.begin(null,"alice",1L,"ETH-USDT-SWAP",false)) {
                ExecutionSpan.finish("REJECTED","ENTRY_SIGNAL_DRIFT");
            }
            assertThat(meter.snapshot("alice",null).counters()).containsEntry("signal_drift",1L)
                    .containsEntry("expired",0L).containsEntry("stale",0L)
                    .containsEntry("risk_rejected",0L).containsEntry("missed",0L);
        }
    }

    @Test void strategyScreensAndOperationalInterruptionsAreNotRiskRejectionsOrMissedTrades() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            for (String reason : List.of("SKIP_NO_SETUP", "SKIP_OVEREXTENDED", "SKIP_NEWS_VETO",
                    "SKIP_DIRECTION_AUDIT_UNAVAILABLE", "JOURNAL_COMMIT_FAILED", "ENTRY_AUTHORIZATION_CHANGED",
                    "ENTRY_ACCOUNT_CHANGED", "DISPATCH_STOPPED", "CONFIRMATION_OVERFLOW", "TRADING_MODE_DISABLED",
                    "SKIP_ENTRY_RISK", "SKIP_RISK_MIN_SIZE", "ENTRY_EXISTING_POSITION", "PAUSED_BELOW_MIN_SIZE",
                    "SKIP_EXIT_PLAN", "ALTS_CORRELATION_GROUP_CAP", "ENTRY_SIGNAL_STALE", "MARKET_UNTRUSTED")) {
                try (var scope = bus.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                    if ("ALTS_CORRELATION_GROUP_CAP".equals(reason)) {
                        ExecutionSpan.riskStart();
                        ExecutionSpan.riskEnd();
                    }
                    ExecutionSpan.finish("REJECTED",reason);
                }
            }
            try (var scope = bus.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                ExecutionSpan.finish("SCREENED","SKIP_OVEREXTENDED");
            }
            try (var scope = bus.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                ExecutionSpan.finish("EXCHANGE_REJECTED","EXCHANGE_CODE");
            }
            var snapshot=meter.snapshot("alice",null);
            assertThat(snapshot.counters()).containsEntry("single_market_screen",1L)
                    .containsEntry("strategy_skipped",3L).containsEntry("execution_blocked",7L)
                    .containsEntry("risk_rejected",6L).containsEntry("exchange_rejected",1L)
                    .containsEntry("expired",1L).containsEntry("stale",1L).containsEntry("missed",0L);
            assertThat(snapshot.traces()).hasSize(20);
            assertThat(snapshot.traces()).anyMatch(t -> "SCREENED".equals(t.status())
                    && "SKIP_OVEREXTENDED".equals(t.reason()));
            assertThat(meter.snapshot("bob",null).counters()).containsEntry("risk_rejected",0L)
                    .doesNotContainKeys("single_market_screen","strategy_skipped","execution_blocked","exchange_rejected");
        }
    }

    @Test void aConfirmedLateAuthorizationCountsOnlyIfItNeverReachedTheWire() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            for (boolean sent : List.of(false,true)) {
                try (var scope=bus.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                    ExecutionSpan.riskStart();
                    ExecutionSpan.riskEnd();
                    ExecutionSpan.committed(12_000);
                    ExecutionSpan.approved();
                    if (sent) ExecutionSpan.submitted();
                    ExecutionSpan.finish("REJECTED","ENTRY_SIGNAL_STALE");
                }
            }
            assertThat(meter.snapshot("alice",null).counters())
                    .containsEntry("risk_rejected",0L).containsEntry("expired",2L).containsEntry("missed",1L);
        }
    }

    @Test void aPersistedIntentCanPrecedeTheRequestButCannotStartAMonotonicSignalTimer() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            var previous = Instant.now().minusSeconds(55);
            try (var scope=ExecutionSpan.enter(bus,"A",null,"ETH-USDT-SWAP","MANUAL")) {
                ExecutionSpan.pendingIntent("ETH-USDT-SWAP",previous,previous.plusSeconds(120));
                ExecutionSpan.evaluated();
                ExecutionSpan.submitted();
            }
            var trace=meter.snapshot("A",null).traces().get(0);
            assertThat(trace.timestamps()).containsEntry("intentCreatedAt",previous)
                    .containsKeys("signalExpiresAt","signalEvaluatedAt","orderSubmittedAt")
                    .doesNotContainKey("signalDetectedAt");
            assertThat(trace.stages()).containsKeys("trigger_submit","trigger_evaluation").doesNotContainKey("signal_submit");
        }
    }

    @Test void scanStartAndLaterCandidateEvaluationAreSeparateAndAMatchingIntentPreservesTheSignalClock() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            try (var scope=ExecutionSpan.enter(bus,"A",1L,null,"SCAN")) {
                ExecutionSpan.roundStarted();
                var observed = Instant.now();
                ExecutionSpan.signal("selected","BTC-USDT-SWAP",observed,null,null);
                ExecutionSpan.evaluated();
                ExecutionSpan.pendingIntent("BTC-USDT-SWAP",Instant.now(),Instant.now().plusSeconds(120));
                ExecutionSpan.submitted();
            }
            var trace=meter.snapshot("A",null).traces().get(0);
            assertThat(trace.stages()).containsKeys("signal_submit","trigger_evaluation","trigger_submit");
            var times=trace.timestamps();
            assertThat(times.get("roundStartedAt")).isBeforeOrEqualTo(times.get("signalDetectedAt"));
            assertThat(times.get("signalEvaluatedAt")).isAfterOrEqualTo(times.get("signalDetectedAt"));
            assertThat(times.get("intentCreatedAt")).isAfterOrEqualTo(times.get("signalEvaluatedAt"));
        }
    }

    @Test void aProtectiveSubmissionHasNoInventedEntrySignalLatency() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus, DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            var event = new ExecutionPulse.Trigger("A","ETH-USDT-SWAP","POSITION",null,
                    null,Instant.now(),System.nanoTime());
            try (var scope = bus.begin(event,"A",1L,event.symbol(),true)) {
                ExecutionSpan.submitted();
            }
            var report = meter.snapshot("A",null);
            var trace = report.traces().get(0);
            assertThat(trace.timestamps()).doesNotContainKey("signalDetectedAt");
            assertThat(trace.stages()).containsKeys("trigger_submit","protection").doesNotContainKey("signal_submit");
            assertThat(report.phases()).doesNotContainKey("signal_submit");
        }
    }

    @Test void localTimerAndCandleBucketAreNotExchangeTransmissionTimes() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,
                new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            var received = Instant.now();
            for (String cause : java.util.List.of("TIMER","CANDLE","BOOK","ORDER")) {
                var exchange = received.minusMillis(17);
                var event = new ExecutionPulse.Trigger(null,"ETH-USDT-SWAP",cause,null,
                        exchange,received,System.nanoTime());
                try (var scope = bus.begin(event,"A",1L,"ETH-USDT-SWAP",false)) {
                    ExecutionSpan.signal("trace"+cause,"ETH-USDT-SWAP",received,received.plusSeconds(5),null);
                }
                var found = meter.snapshot("A",null).traces().stream()
                        .filter(t -> t.cause().equals(cause)).findFirst().orElseThrow();
                assertThat(found.timestamps()).containsEntry("localReceivedAt",received);
                if (cause.equals("TIMER") || cause.equals("CANDLE")) {
                    assertThat(found.timestamps()).doesNotContainKey("exchangeEventAt");
                } else {
                    assertThat(found.timestamps()).containsEntry("exchangeEventAt",exchange);
                }
            }
        }
    }

    @Test void parallelReadsCarryOnlyIndependentMeasurementIdentityAndDoNotLeakAcrossWorkerReuse() throws Exception {
        var pulse = new ExecutionPulse();
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var telemetry = new ExecutionTelemetry(pulse, DEMO, new TimingStore(db(), new ObjectMapper(), DEMO))) {
            for (String expected : List.of("alice", "bob")) {
                try (var ignored = ExecutionSpan.enter(pulse, expected, 1L, "ETH-USDT-SWAP", "TIMER");
                     var batch = new ParallelApiWindow()) {
                    var read = worker.submit(() -> batch.capture(() -> {
                        assertThat(com.example.quant.auth.AuthUserContext.currentUsername()).isEmpty();
                        assertThat(com.example.quant.auth.AuthUserContext.requiresBoundOkxAccount()).isFalse();
                        com.example.quant.auth.AuthUserContext.runAs("different",
                                () -> assertThat(ParallelApiWindow.parentOwner()).isEqualTo(expected));
                        return ParallelApiWindow.parentOwner();
                    }));
                    assertThat(read.get(2, TimeUnit.SECONDS)).isEqualTo(expected);
                }
                assertThat(worker.submit(ParallelApiWindow::parentOwner).get(2, TimeUnit.SECONDS)).isNull();
            }
        } finally { worker.shutdownNow(); }
    }

    @Test void privateOrderLanesReportTheirCombinedDepthAndBecomeIdleWithoutAnotherSocketEvent() throws Exception {
        var bus = new ExecutionPulse();
        var workers = new com.example.quant.realtime.live.PrivateSocketWorkers(bus);
        var started = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        try (var m = new ExecutionTelemetry(bus,DEMO,new TimingStore(db(),new ObjectMapper(),DEMO))) {
            Runnable held = () -> {
                started.countDown();
                try { release.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            };
            assertThat(workers.order("a",held)).isTrue();
            assertThat(workers.order("b",held)).isTrue();
            assertThat(started.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(workers.order("a",() -> {})).isTrue();
            assertThat(m.snapshot("a",null).queues())
                    .contains(new ExecutionTelemetry.QueueDepth("private_orders",2,1,512));
            release.countDown();
            org.awaitility.Awaitility.await().atMost(3,TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(m.snapshot("a",null).queues())
                            .contains(new ExecutionTelemetry.QueueDepth("private_orders",0,0,512)));
        } finally {
            release.countDown();
            workers.close();
        }
    }

    @Test void protectionDurationAloneDoesNotEstablishVerifiedProtection() {
        var bus = new ExecutionPulse();
        try (var meter = new ExecutionTelemetry(bus,DEMO,new TimingStore(db(),new ObjectMapper(),DEMO))) {
            try (var pass = bus.begin(new ExecutionPulse.Trigger("ann","BTC-USDT-SWAP","TIMER",null,
                    null,Instant.now(),System.nanoTime()),"ann",19L,"BTC-USDT-SWAP",true)) {
                // A dispatch may return without an exchange read, for example on account lock contention.
            }
            var report = meter.snapshot("ann",null);
            assertThat(report.phases()).containsKey("protection");
            assertThat(report.protection()).isEqualTo("UNKNOWN");
        }
    }


    @Test void olderMarketEnvelopesCannotReplaceHealthAndDelayBelowClockUncertaintyStaysUnknown() {
        var bus = new ExecutionPulse();
        try (var m = new ExecutionTelemetry(bus,DEMO,new TimingStore(db(),new ObjectMapper(),DEMO))) {
            Instant now = Instant.now();
            bus.clock(10,15,now.minusSeconds(10));
            m.marketTime(now.minusMillis(2),now);
            assertThat(m.snapshot("owner",null).marketDelayMs()).isNull();
            m.marketTime(now.minusSeconds(1),now.minusSeconds(8));
            assertThat(m.snapshot("owner",null).marketAt()).isEqualTo(now);
            m.marketTime(now.minusMillis(100),now.plusMillis(2));
            assertThat(m.snapshot("owner",null).marketDelayMs()).isEqualTo(112.0);
            bus.clock(10,15,now.minusSeconds(120));
            assertThat(m.snapshot("owner",null).marketDelayMs()).isNull();
        }
    }

    @Test void expireBeforeEvaluationIsNotEvidenceOfALostOrderAndTimeoutStaysWithItsOwner() {
        var pulse = new ExecutionPulse();
        try (var m = new ExecutionTelemetry(pulse,DEMO,new TimingStore(db(),new ObjectMapper().findAndRegisterModules(),DEMO))) {
            try (var scope = pulse.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                ExecutionSpan.finish("EXPIRED","EVENT_EXPIRED");
            }
            try (var scope = pulse.begin(null,"alice",1L,"BTC-USDT-SWAP",false)) {
                pulse.count("api_timeout");
                ExecutionSpan.stage("api",7_000_000L);
                ExecutionSpan.finish("REJECTED","ENTRY_ORDER_EXPIRED");
            }
            var snapshot = m.snapshot("alice",null);
            assertThat(snapshot.counters()).containsEntry("event_expired",1L).containsEntry("expired",1L)
                    .containsEntry("api_timeout",1L).containsEntry("missed",0L).containsEntry("timeout",1L).containsEntry("risk_rejected",0L);
            assertThat(snapshot.phases().get("api").timeouts()).isOne();
            assertThat(m.snapshot("bob",null).counters()).containsEntry("timeout",0L);
        }
    }

    @Test void percentilesUseBoundedNearestRankAndNoEmptyZeros() {
        var s = new ExecutionTelemetry.Window(100);
        for (int n=0;n<=100;n++) s.add(n * 1_000_000L);
        var timing = s.report();
        assertThat(timing.count()).isEqualTo(100);
        assertThat(timing.p50()).isEqualTo(50);
        assertThat(timing.p90()).isEqualTo(90);
        assertThat(timing.p95()).isEqualTo(95);
        assertThat(timing.p99()).isEqualTo(99);
        assertThat(timing.max()).isEqualTo(100);
        assertThat(timing.mean()).isEqualTo(50.5);
        assertThat(java.util.Arrays.stream(timing.distribution()).sum()).isEqualTo(100);
    }

    @Test void onlyExactOwnerVenueCanReadTimelinesAndMissingAckIsNeverInferred() {
        var pulse = new ExecutionPulse();
        var db = db();
        var store = new TimingStore(db, new ObjectMapper().findAndRegisterModules(), DEMO);
        try (var m = new ExecutionTelemetry(pulse,DEMO,store)) {
            var now = Instant.now();
            var event = new ExecutionPulse.Trigger(null,"ETH-USDT-SWAP","BOOK",null,now.minusMillis(8),now,System.nanoTime());
            try(var scope = pulse.begin(event,"Alice",11L,"ETH-USDT-SWAP",false)) {
                ExecutionSpan.signal("decision1","ETH-USDT-SWAP",now,now.plusSeconds(5),null);
                ExecutionSpan.stage("strategy",3_000_000);
                ExecutionSpan.riskStart();
                ExecutionSpan.stage("api",1000L);
                ExecutionSpan.riskEnd();
                ExecutionSpan.committed(700_000);
                ExecutionSpan.submitted();
                ExecutionSpan.finish("UNKNOWN","ORDER_OUTCOME_UNKNOWN");
            }
            var snap = m.snapshot("Alice",null);
            assertThat(snap.traces()).hasSize(1);
            var trace = snap.traces().get(0);
            assertThat(trace.timestamps()).containsKeys("journalCommittedAt","orderSubmittedAt","signalExpiresAt")
                    .doesNotContainKeys("exchangeAcknowledgedAt","firstFillAt","finalFillAt");
            assertThat(trace.stages()).containsKeys("strategy","risk_total","commit","trigger_submit")
                    .doesNotContainKeys("ack","market_transport");
            assertThat(snap.counters()).containsEntry("unknown_order",1L);
            assertThat(m.snapshot("alice",null).traces()).isEmpty();
            assertThat(m.snapshot("Alice","other").traces()).isEmpty();
            assertThat(m.snapshot("bob",null).phases()).doesNotContainKey("strategy");
            store.save("Alice",trace);
            store.save("Alice",trace);
            assertThat(store.recent("Alice","decision1")).hasSize(1);
            assertThat(store.recent("alice","decision1")).isEmpty();
            assertThat(new TimingStore(db,new ObjectMapper().findAndRegisterModules(),
                    new TradingProperties(TradingMode.LIVE,true,60,false)).recent("Alice","decision1")).isEmpty();
        }
    }

    @Test void noTimingSchemaOrFutureClockDoesNotBlockProtectionAndNoMiscountOfMissedOrders() {
        var pulse = new ExecutionPulse();
        var db = db();
        db.execute("DROP TABLE quant_execution_timing");
        try (var m = new ExecutionTelemetry(pulse,DEMO,new TimingStore(db,new ObjectMapper(), DEMO))) {
            var now = Instant.now();
            pulse.market(new MarketEvent.TickEvent("ETH-USDT-SWAP",null,null,null,null,now.plusSeconds(1),now));
            try (var scope = pulse.begin(null,"alice",1L,"ETH-USDT-SWAP",true)) {
                ExecutionSpan.finish("REJECTED","ENTRY_SIGNAL_STALE");
            }
            var snapshot = m.snapshot("alice",null);
            assertThat(snapshot.phases()).containsKey("protection");
            assertThat(snapshot.marketDelayMs()).isNull();
            assertThat(snapshot.counters().getOrDefault("missed",0L)).isZero();
            assertThat(snapshot.counters().get("expired")).isEqualTo(1L);
        }
    }

    @Test void decisionHandoffIsSingleUseAndDoesNotLeakBetweenWorkers() throws Exception {
        var p = new ExecutionPulse();
        var db = db();
        try (var m = new ExecutionTelemetry(p,DEMO,new TimingStore(db,new ObjectMapper().findAndRegisterModules(),DEMO))) {
            var span = p.begin(null,"alice",1L,"BTC-USDT-SWAP",false);
            ExecutionSpan.signal("same","BTC-USDT-SWAP",Instant.now(),null,null);
            ExecutionSpan.stage("features",4_000_000);
            Runnable resume = ExecutionSpan.suspend();
            ExecutionSpan.stage("same_thread_other_job",1);
            span.close();
            assertThat(m.snapshot("alice",null).traces()).isEmpty();
            var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                pool.submit(() -> {
                    resume.run();
                    try { ExecutionSpan.stage("confirm",6_000_000); }
                    finally { span.close(); }
                    org.assertj.core.api.Assertions.assertThatThrownBy(resume::run).isInstanceOf(IllegalStateException.class);
                    ExecutionSpan.stage("next_task",1);
                }).get(2,java.util.concurrent.TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
            var rows=m.snapshot("alice","same").traces();
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).stages()).containsOnlyKeys("features","confirm");
            assertThat(m.snapshot("bob",null).traces()).isEmpty();
        }
    }

    @Test void accountAndInstrumentInvalidationRemainLocal() {
        var p = new ExecutionPulse();
        var start = p.accountVersion("alice");
        p.account("bob", null, "FILL", null, Instant.now());
        assertThat(p.accountVersion("alice")).isEqualTo(start);
        p.account("alice","BTC-USDT-SWAP","POSITION",null,Instant.now());
        assertThat(p.accountVersion("alice")).isGreaterThan(start);
    }
}

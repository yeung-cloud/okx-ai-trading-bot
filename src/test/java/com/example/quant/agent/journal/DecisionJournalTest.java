package com.example.quant.agent.journal;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;

class DecisionJournalTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:events_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final DataSourceTransactionManager tx = new DataSourceTransactionManager(source);
    private DecisionJournal journal;
    private final String symbol = "BTC-USDT-SWAP";
    private final Map<String,Object> payload = Map.of("instId", symbol, "clOrdId", "test1", "side", "buy", "sz", "2");
    private final Map<String,Object> risk = Map.of("estimatedLoss", "2.1", "price", "55", "stop", "54");

    private DecisionJournal create(TradingMode mode) {
        return new DecisionJournal(db, tx, new ObjectMapper().findAndRegisterModules(), new TradingProperties(mode, true, 60, false));
    }

    @BeforeEach void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
        journal = create(TradingMode.DEMO);
        AuthUserContext.setCurrentUsername("ann");
    }

    @AfterEach void reset() { AuthUserContext.clear(); }

    @Test void rejectedJournalFailureRetriesAfterRecoveryWithOriginalIdentity() {
        String key = "deferred-rejection";
        db.execute("alter table quant_decision_event rename to temporarily_unavailable");
        journal.observe("ann",key,"scan",1L,symbol,"SHORT","REJECTED","RISK_LIMIT",BigDecimal.ONE,
                Map.of("limit",60));
        db.execute("alter table temporarily_unavailable rename to quant_decision_event");
        journal.compensate();
        journal.compensate();
        org.awaitility.Awaitility.await().atMost(2,java.util.concurrent.TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(db.queryForObject("select count(*) from quant_decision_event where owner_name='ann' and venue='DEMO' "
                        + "and decision_id=? and stage='REJECTED' and reason_code='RISK_LIMIT'",Integer.class,key)).isOne());
        assertThat(journal.timeline(key,5)).singleElement().satisfies(e -> assertThat(e.facts().path("limit").asInt()).isEqualTo(60));
        journal.shutdown();
    }

    @Test void candidateRejectionsMoveBehindCriticalOrderWhilePreservingOriginalObservationTime() {
        try (var scope=DecisionTrace.begin("scan",1L)) {
            journal.observe("ann","reject","scan",1L,symbol,"LONG","REJECTED","LIQUIDITY",null,risk);
            journal.prepare("pass",symbol,"SHORT",1L,"scan",risk);
            assertThat(journal.timeline("pass",10)).hasSize(1);
            assertThat(journal.timeline("reject",10)).isEmpty();
        }
        assertThat(journal.timeline("reject",10).get(0).at()).isBeforeOrEqualTo(journal.timeline("pass",10).get(0).at());
    }

    @Test void intentIsDurableBeforeExchangeAndSubmitCannotCrossAccountOrMode() {
        new TransactionTemplate(tx).executeWithoutResult(t -> {
            journal.prepare("test1", symbol, "LONG", null, "scan", risk);
            t.setRollbackOnly();
        });
        assertThat(journal.timeline("test1", 20)).hasSize(1);
        var live = create(TradingMode.LIVE);
        assertThat(live.timeline("test1", 20)).isEmpty();
        assertThatThrownBy(() -> live.authorize(payload, risk)).hasMessageContaining("INTENT");
        AuthUserContext.runAs("bob", () -> {
            assertThat(journal.timeline("test1", 20)).isEmpty();
            assertThatThrownBy(() -> journal.authorize(payload, risk)).hasMessageContaining("INTENT");
        });
        journal.authorize(payload, risk);
        assertThat(journal.timeline("test1", 20)).extracting(DecisionJournal.Event::stage)
                .containsExactly("AUTHORIZED", "PREPARED");
    }

    @Test void insensitiveDatabaseComparisonsCannotChangeOwnerOrClientIdentity() {
        var collation = JournalFixture.create();
        collation.prepare("Test1", symbol, "LONG", 11L, "s", risk);
        assertThat(collation.timeline("test1", 10)).isEmpty();
        assertThat(collation.related(java.util.List.of("test1"))).isEmpty();
        assertThatThrownBy(() -> collation.authorize(payload, risk)).hasMessageContaining("MISSING");
        AuthUserContext.runAs("ANN", () -> {
            assertThat(collation.timeline("Test1", 10)).isEmpty();
            assertThat(collation.search(null,null,null,null,10)).isEmpty();
            assertThat(collation.related(java.util.List.of("Test1"))).isEmpty();
            assertThatThrownBy(() -> collation.authorize(Map.of("clOrdId","Test1","side","buy","instId",symbol),risk))
                    .hasMessageContaining("MISSING");
        });
    }

    @Test void manualSelectionSurvivesRequestBoundaryWithoutReusingSomeoneElsesEvidence() {
        var run = new com.example.quant.agent.platform.AgentRunEntity();
        run.setAgentId(9L);
        run.setScanRunId("scan-abc");
        run.setRunMode("MANUAL_CONFIRM");
        run.setDecision("MANUAL_ORDER_CREATED");
        run.setSelectedInstId(symbol);
        run.setSelectedDirection("LONG");
        run.setUserName("ann");
        try (var scope = DecisionTrace.begin("scan-abc",9L)) {
            DecisionTrace.signal(Map.of("price","54","score",83,"candidate","LONG"));
            DecisionTrace.linkPending("test1","order-a");
            journal.agentRun(run,null,java.util.List.of());
        }
        var facts = Map.of("price","55","pendingId","order-a");
        journal.prepare("test1",symbol,"LONG",null,null,facts);
        journal.authorize(payload, facts);
        assertThat(journal.timeline("test1",20)).hasSize(3).allSatisfy(e -> {
            assertThat(e.agentId()).isEqualTo(9L);
            assertThat(e.scanId()).isEqualTo("scan-abc");
            assertThat(e.facts().get("pendingId").asText()).isEqualTo("order-a");
        });
        assertThat(journal.timeline("test1",20).get(1).facts().at("/signal/score").asInt()).isEqualTo(83);
        AuthUserContext.runAs("bob",() -> {
            journal.prepare("test1",symbol,"LONG",null,null,facts);
            assertThat(journal.timeline("test1",10)).singleElement().satisfies(e -> {
                assertThat(e.agentId()).isNull();
                assertThat(e.facts().has("signal")).isFalse();
            });
        });
    }

    @Test void concurrentSubmissionClaimsOnlyOnce() throws Exception {
        journal.prepare("test1", symbol, "LONG", null, "scan", risk);
        Callable<Boolean> claim = () -> AuthUserContext.callAs("ann", () -> {
            try { journal.authorize(payload, risk); return true; }
            catch (IllegalStateException ex) { return false; }
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(claim);
            var b = pool.submit(claim);
            assertThat(a.get()).isNotEqualTo(b.get());
        } finally { pool.shutdownNow(); }
    }

    @Test void runContextFollowsTheRightOrderAndCannotBleedIntoTheNextAgent() {
        var trace = DecisionTrace.current();
        assertThat(trace).isNull();
        try (var round = DecisionTrace.begin("one", 2L)) {
            DecisionTrace.signal(DecisionJournal.fields("price", "55", "longScore", "72", "shortScore", "40"));
            journal.prepare("test1", symbol, "LONG", null, null, risk);
            assertThat(round.id()).isEqualTo("test1");
            try (var other = DecisionTrace.begin("two", 3L)) {
                journal.prepare("test2", symbol, "SHORT", null, null, risk);
                assertThat(other.id()).isEqualTo("test2");
            }
            assertThat(DecisionTrace.current()).isSameAs(round);
        }
        assertThat(DecisionTrace.current()).isNull();
        var known = journal.timeline("test1", 2).get(0);
        assertThat(known.agentId()).isEqualTo(2L);
        assertThat(known.scanId()).isEqualTo("one");
        assertThat(known.facts().at("/signal/longScore").asText()).isEqualTo("72");
        assertThat(journal.timeline("test2", 2).get(0).facts().at("/signal/longScore").isMissingNode()).isTrue();
    }

    @Test void committedPartialFillsAreIdempotentAndNeverSubstituteAnExpectedPrice() {
        journal.prepare("test1", symbol, "LONG", 7L, "scan", Map.of("price", "100"));
        journal.authorize(payload, Map.of("price", "101", "size", "2"));
        var stamp = journal.timeline("test1", 2).get(0).at().plusMillis(50);
        var fill = new DecisionJournal.Fill("ann", "DEMO", "test1", symbol, "order", "fill1", "buy", "ENTRY",
                new BigDecimal("102"), new BigDecimal("0.3"), BigDecimal.ONE.negate(), "USDT", stamp, null, null);
        new TransactionTemplate(tx).executeWithoutResult(t -> {
            journal.fill(fill);
            assertThat(journal.timeline("test1", 20)).hasSize(2);
            t.setRollbackOnly();
        });
        assertThat(journal.timeline("test1", 20)).hasSize(2);
        new TransactionTemplate(tx).executeWithoutResult(t -> journal.fill(fill));
        journal.fill(fill);
        create(TradingMode.LIVE).fill(fill);
        var events = journal.timeline("test1", 20);
        assertThat(events).hasSize(3);
        assertThat(events.get(0).price()).isEqualByComparingTo("102");
        assertThat(events.get(0).facts().get("latencyMs").asLong()).isEqualTo(50);
        assertThat(events.get(0).facts().get("adverseBps").asDouble()).isCloseTo(99.0099, within(0.001));
        assertThat(events.get(0).facts().get("size").asDouble()).isEqualTo(0.3);
        assertThat(events.get(0).agentId()).isEqualTo(7L);
        assertThat(create(TradingMode.LIVE).timeline("test1", 20)).isEmpty();
        assertThat(DecisionJournal.adverseBps("sell", new BigDecimal("100"), new BigDecimal("99"))).isEqualByComparingTo("100");
        assertThat(DecisionJournal.adverseBps("buy", null, BigDecimal.TEN)).isNull();
    }

    @Test void holdingReviewHasItsOwnIdAndNeverWritesThroughARolledBackParent() {
        var t = java.time.Instant.parse("2026-12-10T11:03:00Z");
        var sample = new DecisionJournal.Holding("ann", "DEMO", 3L, 7L, "entry1", symbol, "long", t,
                BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("9"), new BigDecimal("-1"));
        new TransactionTemplate(tx).executeWithoutResult(s -> {
            journal.holding(sample);
            s.setRollbackOnly();
        });
        assertThat(journal.timeline(null, 3)).isEmpty();
        journal.recordHolding(sample);
        journal.recordHolding(sample);
        assertThat(journal.timeline(null, 3)).singleElement().satisfies(e -> {
            assertThat(e.decisionId()).startsWith("hold-").isNotEqualTo("entry1");
            assertThat(e.stage()).isEqualTo("HOLD_REVIEW");
            assertThat(e.facts().path("entryId").asText()).isEqualTo("entry1");
            assertThat(e.facts().path("pnlR").asInt()).isEqualTo(-1);
            assertThat(e.direction()).isEqualTo("LONG");
        });
        db.execute("DROP TABLE quant_decision_event");
        assertThatCode(() -> journal.recordHolding(sample)).doesNotThrowAnyException();
    }

    @Test void settlementRequiresAnAuthorizedEntryAndNeverDuplicatesReconciliation() {
        journal.prepare("test1", symbol, "LONG", 7L, "scan", Map.of("price", "100"));
        journal.authorize(payload, Map.of("price", "101", "pendingId", "pend1"));
        var now = java.time.Instant.now();
        var settlement = new DecisionJournal.Settlement("ann", "DEMO", "pend1", symbol, now, BigDecimal.TEN,
                new BigDecimal("99"), BigDecimal.ONE, BigDecimal.ZERO);
        journal.settle(settlement);
        journal.settle(settlement);
        journal.settle(new DecisionJournal.Settlement("ann", "DEMO", "unknown", symbol, now, BigDecimal.TEN,
                new BigDecimal("99"), BigDecimal.ONE, BigDecimal.ZERO));
        assertThat(journal.timeline(null, 6)).hasSize(3);
        var event = journal.timeline("test1", 3).get(0);
        assertThat(event.stage()).isEqualTo("EXIT");
        assertThat(event.scanId()).isEqualTo("scan");
        assertThat(event.facts().path("netPnl").asInt()).isEqualTo(10);
        assertThat(event.agentId()).isEqualTo(7L);
    }

    @Test void unavailableStorageBlocksNewRiskButNonCriticalStatusRemainsBestEffort() {
        db.execute("DROP TABLE quant_decision_event");
        assertThatThrownBy(() -> journal.prepare("test1", symbol, "LONG", null, "scan", risk))
                .hasMessageContaining("JOURNAL");
        journal.observe("ann", "test1", null, null, symbol, "LONG", "EXIT", "STOP", BigDecimal.ONE, Map.of());
    }
}

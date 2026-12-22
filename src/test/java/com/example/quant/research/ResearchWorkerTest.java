package com.example.quant.research;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileEntity;
import com.example.quant.ai.UserLlmProfileRepository;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.agent.journal.JournalReportSource;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.scout.MarketScout;
import com.example.quant.news.ResearchNewsReader;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static com.example.quant.research.ResearchAnalystTest.*;
import static com.example.quant.research.ResearchEvidenceTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ResearchWorkerTest {
    private static final String GRANTS =
            """
            [{"owner":"ann","venue":"DEMO","profileId":7,"model":"research-v1"}]
            """;
    private static final String ENDPOINT = "https://api.openai.com/v1";
    private static final Clock CLOCK = Clock.fixed(T.plusSeconds(5), ZoneOffset.UTC);
    private final DriverManagerDataSource source = new DriverManagerDataSource("jdbc:h2:mem:research_" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final AiAnalysisService ai = mock(AiAnalysisService.class);
    private final UserLlmProfileService profiles = mock(UserLlmProfileService.class);
    private final UserLlmProfileRepository active = mock(UserLlmProfileRepository.class);
    private final ResearchNewsReader news = mock(ResearchNewsReader.class);
    private final MarketScout scout = mock(MarketScout.class);
    private final ResearchInputs inputs = new ResearchInputs(JSON, "");
    private final BlockscoutSource chain = new BlockscoutSource(inputs, false, CLOCK, url -> { throw new AssertionError(); });
    private final List<AutoCloseable> resources = new ArrayList<>();
    private final ResearchStore demo = store(TradingMode.DEMO);
    private final ResearchStore live = store(TradingMode.LIVE);
    private final LlmRuntimeConfig runtime = new LlmRuntimeConfig(ENDPOINT, "offline-placeholder", "research-v1");

    @BeforeEach void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql"),
                new ClassPathResource("db/migration/V89__research_report.sql")).execute(source);
        AuthUserContext.setCurrentUsername("ann");
    }

    @AfterEach void stop() throws Exception {
        AuthUserContext.clear();
        for (var resource : resources) resource.close();
        chain.close();
    }

    private ResearchStore store(TradingMode venue) {
        return new ResearchStore(db, new TradingProperties(venue, true, 60, false), JSON);
    }

    private ResearchWorker worker(ResearchStore store, boolean enabled, String grants, long timeout) {
        var model = new ResearchModel(ai, profiles, active, JSON, enabled, grants, Duration.ofMillis(timeout));
        var worker = new ResearchWorker(store, news, scout, inputs, chain, model, true, CLOCK);
        resources.add(worker);
        resources.add(model);
        return worker;
    }

    private void insert(int id, String owner, String venue, String stage) {
        var e = event(stage);
        db.update("""
                INSERT INTO quant_decision_event (id,owner_name,venue,decision_id,scan_id,inst_id,
                    direction,stage,reference_price,rule_version,observed_at,facts)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, owner, venue, "decision-" + id, e.scanId(), e.symbol(), e.direction(), e.stage(),
                e.price(), e.version(), Timestamp.from(e.at()), e.facts().toString());
    }

    private UserLlmProfileEntity allow() {
        var profile = new UserLlmProfileEntity();
        profile.setId(7L);
        profile.setUserName("ann");
        profile.setModelName(runtime.modelName());
        profile.setActive(true);
        profile.setBaseUrl(runtime.baseUrl());
        when(active.findAllByUserNameAndActiveTrue("ann")).thenReturn(List.of(profile));
        when(profiles.resolveRuntimeConfig("ann", 7L)).thenReturn(Optional.of(runtime));
        return profile;
    }

    private JsonNode report(long id) { return demo.forEvents(List.of(id)).get(id); }

    private void expect(long id, String status) {
        await().atMost(4, TimeUnit.SECONDS).untilAsserted(() -> AuthUserContext.runAs("ann", () -> {
            assertThat(report(id)).isNotNull();
            assertThat(report(id).at("/ai/status").asText()).isEqualTo(status);
        }));
    }

    @Test void lateAiTimingsAndFailuresAreVisibleOnlyToTheOwnerOfTheCommittedDecision() throws Exception {
        allow();
        var bus = new com.example.quant.latency.ExecutionPulse();
        var metrics = new TradingProperties(TradingMode.DEMO,true,60,false);
        var never = new CountDownLatch(1);
        var reply = new CompletableFuture<ResearchAnalyst.Opinion>();
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString())).thenAnswer(call -> {
            try { never.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return answer(false);
        });
        try (var telemetry = new com.example.quant.latency.ExecutionTelemetry(bus,metrics,
                     mock(com.example.quant.latency.TimingStore.class));
             var model = new ResearchModel(ai,profiles,active,JSON,true,GRANTS,Duration.ofMillis(120))) {
            org.springframework.test.util.ReflectionTestUtils.setField(model,"pulse",bus);
            model.submit("ann","DEMO",collect("PREPARED"),reply::complete);
            assertThat(reply.get(3,TimeUnit.SECONDS).status()).isEqualTo("TIMEOUT");
            var bob = telemetry.snapshot("bob",null);
            assertThat(bob.phases()).doesNotContainKey("ai_research");
            assertThat(bob.counters()).containsEntry("timeout",0L);
            var ann = telemetry.snapshot("ann",null);
            assertThat(ann.phases().get("ai_research").timeouts()).isOne();
            assertThat(ann.counters()).containsEntry("ai_research_timeout",1L).containsEntry("timeout",1L);
        } finally { never.countDown(); }
    }

    @Test void disabledModelLeavesOnlyUserAndVenueScopedRulesAndNoRawAccountData() {
        insert(1, "ann", "DEMO", "PREPARED");
        insert(2, "bob", "DEMO", "HOLD_REVIEW");
        insert(3, "ann", "LIVE", "PAPER_ENTRY");
        insert(4, "ann", "DEMO", "REJECTED");
        insert(5, "ann", "DEMO", "EXIT");
        when(news.articles(SYMBOL, T)).thenThrow(new IllegalStateException("upstream private body"));
        when(scout.frame("s1")).thenThrow(new IllegalStateException("unavailable"));
        var worker = worker(demo, false, GRANTS, 500);
        worker.drain();
        worker.drain();
        var ids = List.of(1L, 2L, 3L, 4L, 5L);
        assertThat(demo.forEvents(ids)).containsOnlyKeys(1L, 4L);
        assertThat(live.forEvents(ids)).isEmpty();
        worker(live, false, GRANTS, 500).drain();
        assertThat(live.forEvents(ids)).containsOnlyKeys(3L);
        AuthUserContext.runAs("bob", () -> assertThat(demo.forEvents(ids)).containsOnlyKeys(2L));
        AuthUserContext.runAs("ANN", () -> assertThat(demo.forEvents(ids)).isEmpty());
        assertThat(report(1).path("generatedAt").asText()).isEqualTo("2026-12-22T12:00:05Z");
        assertThat(report(1).path("asOf").asText()).isEqualTo(T.toString());
        assertThat(report(1).path("mode").asText()).isEqualTo("RULES");
        assertThat(report(1).at("/ai/status").asText()).isEqualTo("DISABLED");
        assertThat(report(1).toString()).doesNotContain("ann", "sensitive", "123456", "leverage", "upstream");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_research_report", Integer.class)).isEqualTo(4);
        AuthUserContext.clear();
        assertThat(demo.forEvents(ids)).isEmpty();
        verifyNoInteractions(profiles, active, ai);
    }

    @Test void invalidSignalOrEmptyRejectionNeverGeneratesAnOpinionOrStartsModel() {
        insert(1, "ann", "DEMO", "REJECTED");
        insert(2, "ann", "DEMO", "REJECTED");
        insert(3, "ann", "DEMO", "REJECTED");
        insert(4, "ann", "DEMO", "PREPARED");
        insert(5, "ann", "DEMO", "PREPARED");
        db.update("UPDATE quant_decision_event SET facts=? WHERE id=1", "{\"signal\":{\"symbol\":\"ETH-USDT-SWAP\",\"price\":44}}");
        db.update("UPDATE quant_decision_event SET facts=? WHERE id=2", "{\"signal\":{}}");
        db.update("UPDATE quant_decision_event SET facts=? WHERE id=3", "{\"signal\":{\"at\":\"2027-01-01T00:00:00Z\",\"price\":44}}");
        db.update("UPDATE quant_decision_event SET direction=NULL WHERE id=4");
        db.update("UPDATE quant_decision_event SET reference_price=0 WHERE id=5");
        worker(demo, true, GRANTS, 500).drain();
        assertThat(demo.forEvents(List.of(1L, 2L, 3L, 4L, 5L))).isEmpty();
        verifyNoInteractions(profiles, active, ai);
    }

    @Test void highPrecisionSignalTimeNeverRoundsForwardIntoLaterHeadlines() {
        insert(1, "ann", "DEMO", "PREPARED");
        var instant = T.plusNanos(150);
        var raw = "{\"signal\":{\"at\":" + T.getEpochSecond() + ".000000150,\"price\":25}}";
        db.update("UPDATE quant_decision_event SET facts=? WHERE id=1", raw);
        var future = new ResearchNewsReader.Article("RSS", "ABC later", "https://mirror.org/late",
                T.minusSeconds(2), T.plusNanos(151), "BULLISH");
        when(news.articles(eq(SYMBOL), any())).thenReturn(List.of(future));
        worker(demo, false, GRANTS, 500).drain();
        assertThat(report(1).path("asOf").asText()).isEqualTo(instant.toString());
        assertThat(report(1).at("/narrative/articleCount").asInt()).isZero();
    }

    @Test void decimalSecondsAtWholeSecondBoundaryRemainEligible() {
        insert(1, "ann", "DEMO", "PREPARED");
        var raw = "{\"signal\":{\"at\":" + T.getEpochSecond() + ".000000000,\"price\":25}}";
        db.update("UPDATE quant_decision_event SET facts=? WHERE id=1", raw);
        worker(demo, false, GRANTS, 500).drain();
        assertThat(report(1)).isNotNull();
        assertThat(report(1).path("asOf").asText()).isEqualTo(T.toString());
    }

    @Test void aMisboundReportCannotBeRetrievedByItsStoredOrOriginalOwner() {
        insert(1, "ann", "DEMO", "PREPARED");
        db.update("INSERT INTO quant_research_report(owner_name,venue,event_id,generated_at,finished,payload) "
                + "VALUES(?,?,?,?,?,?)", "bob", "DEMO", 1, Timestamp.from(T), true, "{\"misbound\":true}");
        assertThat(demo.forEvents(List.of(1L))).isEmpty();
        AuthUserContext.runAs("bob", () -> assertThat(demo.forEvents(List.of(1L))).isEmpty());
    }

    @Test void realSpringWiringDefaultsToRulesWithNoProviderOrProfileAccess() {
        insert(1, "ann", "DEMO", "PREPARED");
        new ApplicationContextRunner().withUserConfiguration(ResearchInputs.class, BlockscoutSource.class,
                        ResearchStore.class, ResearchWorker.class, ResearchModel.class)
                .withBean(JdbcTemplate.class, () -> db)
                .withBean(TradingProperties.class, () -> new TradingProperties(TradingMode.DEMO, true, 30, false))
                .withBean(com.fasterxml.jackson.databind.ObjectMapper.class, () -> JSON)
                .withBean(AiAnalysisService.class, () -> ai)
                .withBean(UserLlmProfileService.class, () -> profiles)
                .withBean(UserLlmProfileRepository.class, () -> active)
                .withBean(ResearchNewsReader.class, () -> news)
                .withBean(MarketScout.class, () -> scout)
                .run(context -> {
                    var store = context.getBean(JournalReportSource.class);
                    assertThat(context.getBean(ResearchModel.class).fallback("ann", "DEMO", collect("PREPARED"),
                            CLOCK.instant())).isEqualTo("DISABLED");
                    assertThat(store.forEvents(List.of(1L))).isEmpty();
                    verifyNoInteractions(ai, active, profiles);
                });
    }

    @Test void delayedReportIsMarkedExpiredWithoutAttemptingALateModelCall() {
        insert(1, "ann", "DEMO", "PREPARED");
        db.update("UPDATE quant_decision_event SET observed_at=?, facts=? WHERE id=1",
                Timestamp.from(T.minusSeconds(70)), "{\"price\":45,\"signal\":{\"longScore\":68}}");
        worker(demo, true, GRANTS, 500).drain();
        expect(1, "EXPIRED");
        verifyNoInteractions(profiles, active, ai);
    }

    @Test void explicitGrantRequiresMatchingCurrentProfileAndForbidsRuntimeFallback() {
        insert(1, "ann", "DEMO", "PREPARED");
        insert(2, "bob", "DEMO", "PAPER_ENTRY");
        insert(3, "ann", "LIVE", "PREPARED");
        var other = allow();
        other.setId(8L);
        worker(demo, true, GRANTS, 500).drain();
        worker(live, true, GRANTS, 500).drain();
        await().atMost(4, TimeUnit.SECONDS).untilAsserted(() -> verify(active).findAllByUserNameAndActiveTrue("ann"));
        assertThat(report(1).at("/ai/status").asText()).isEqualTo("UNAVAILABLE");
        AuthUserContext.runAs("bob", () -> assertThat(report(2).at("/ai/status").asText()).isEqualTo("DISABLED"));
        assertThat(live.forEvents(List.of(3L)).get(3L).at("/ai/status").asText()).isEqualTo("DISABLED");
        verifyNoInteractions(profiles, ai);
    }

    @Test void profileRevisionChangeDuringResolutionCancelsTheAttemptWithoutRetry() throws Exception {
        var original = allow();
        original.setUpdatedAt(T.minusSeconds(100));
        var changed = new UserLlmProfileEntity();
        changed.setId(7L);
        changed.setActive(true);
        changed.setBaseUrl(ENDPOINT);
        changed.setUserName("ann");
        changed.setModelName(runtime.modelName());
        changed.setUpdatedAt(T.plusSeconds(1));
        when(active.findAllByUserNameAndActiveTrue("ann")).thenReturn(List.of(original)).thenReturn(List.of(changed));
        var reply = new CompletableFuture<ResearchAnalyst.Opinion>();
        try (var model = new ResearchModel(ai, profiles, active, JSON, true, GRANTS, Duration.ofSeconds(2))) {
            model.submit("ann", "DEMO", collect("PREPARED"), reply::complete);
            assertThat(reply.get(3, TimeUnit.SECONDS).status()).isEqualTo("UNAVAILABLE");
            verifyNoInteractions(ai);
        }
    }

    @Test void providerFailureCannotLeakRawErrorOrRetryOnAnotherProfile() throws Exception {
        allow();
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString()))
                .thenThrow(new IllegalStateException("sensitive remote body"));
        var reply = new CompletableFuture<ResearchAnalyst.Opinion>();
        try (var model = new ResearchModel(ai, profiles, active, JSON, true, GRANTS, Duration.ofSeconds(2))) {
            model.submit("ann", "DEMO", collect("PREPARED"), reply::complete);
            var opinion = reply.get(3, TimeUnit.SECONDS);
            assertThat(opinion.status()).isEqualTo("UNAVAILABLE");
            assertThat(opinion.direction()).isEqualTo("NEUTRAL");
            assertThat(JSON.valueToTree(opinion).toString()).doesNotContain("sensitive", "offline-placeholder", ENDPOINT);
            verify(ai).completeResearchJson(eq(runtime), anyString(), anyString());
            verifyNoMoreInteractions(ai);
            verify(profiles).resolveRuntimeConfig("ann", 7L);
            verifyNoMoreInteractions(profiles);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://api.openai.com/v1", "https://api.openai.com.attacker.test",
            "https://localhost:443/v1", "https://127.0.0.1", "https://example.org@api.openai.com/v1",
            "https://api.openai.com/v1?key=ignored", "https://api.openai.com/v1/private"})
    void activeProfileCannotSelectAnArbitraryEndpoint(String endpoint) {
        insert(1, "ann", "DEMO", "PREPARED");
        var profile = allow();
        profile.setBaseUrl(endpoint);
        when(profiles.resolveRuntimeConfig("ann", 7L)).thenReturn(Optional.of(
                new LlmRuntimeConfig(endpoint, "offline-placeholder", runtime.modelName())));
        worker(demo, true, GRANTS, 500).drain();
        await().atMost(4, TimeUnit.SECONDS).untilAsserted(() -> verify(active).findAllByUserNameAndActiveTrue("ann"));
        assertThat(report(1).at("/ai/status").asText()).isEqualTo("UNAVAILABLE");
        verifyNoInteractions(ai);
    }

    /** Optional real-time fault experiment. Synthetic model and source transports only, no credentials or service. */
    public static void main(String[] args) throws Exception {
        if (args.length!=1) throw new IllegalArgumentException("new offline benchmark directory required");
        var test = new ResearchWorkerTest();
        test.setup();
        try { test.runStallExperiment(args[0]); }
        finally { test.stop(); }
    }

    private void runStallExperiment(String out) throws Exception {
        insert(1,"ann","DEMO","HOLD_REVIEW");
        allow();
        var begun = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var blockers = new CountDownLatch(2);
        var elapsed = new java.util.concurrent.atomic.AtomicLong();
        when(ai.completeResearchJson(eq(runtime),anyString(),anyString())).thenAnswer(call -> {
            long start = System.nanoTime();
            begun.countDown();
            while (System.nanoTime()-start < 30_000_000_000L) {
                try { TimeUnit.MILLISECONDS.sleep(20); }
                catch (InterruptedException ignored) { /* a provider ignoring the 8 second cancellation */ }
            }
            elapsed.set(System.nanoTime()-start);
            returned.countDown();
            return answer(true);
        });
        var worker = worker(demo,true,GRANTS,8000);
        worker.schedule();
        assertThat(begun.await(3,TimeUnit.SECONDS)).isTrue();
        var held = new CountDownLatch(1);
        when(news.articles(anyString(),any())).thenAnswer(call -> {
            blockers.countDown();
            held.await(40,TimeUnit.SECONDS);
            throw new IllegalStateException("injected news timeout");
        });
        insert(2,"bob","DEMO","PREPARED");
        worker.schedule();
        try (var source = new BlockscoutSource(inputs,true,CLOCK,uri -> {
            blockers.countDown();
            try { held.await(40,TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            throw new java.net.SocketTimeoutException("injected chain timeout");
        })) {
            var request = new Thread(() -> source.poll(new ResearchInputs.Snapshot(List.of(MAP),List.of(),List.of())));
            request.setDaemon(true);
            request.start();
            try {
                assertThat(blockers.await(3,TimeUnit.SECONDS)).isTrue();
                long started = System.nanoTime();
                com.example.quant.agent.platform.SingleSymbolP0Benchmark.main(new String[]{"V2","smoke",out});
                long end = System.nanoTime();
                assertThat(returned.getCount()).as("AI remained blocked through entry and protection").isOne();
                assertThat(returned.await(33,TimeUnit.SECONDS)).isTrue();
                assertThat(elapsed.get()).isGreaterThanOrEqualTo(30_000_000_000L);
                expect(1,"TIMEOUT");
                System.out.printf(java.util.Locale.ROOT,
                        "FAULT_SHADOW provider_ms=%.3f engine_batch_ms=%.3f news=blocked chain=blocked late_ai=discarded%n",
                        elapsed.get()/1e6,(end-started)/1e6);
            } finally {
                held.countDown();
                request.join(2000);
            }
            assertThat(request.isAlive()).isFalse();
            await().atMost(2,TimeUnit.SECONDS).untilAsserted(() ->
                    AuthUserContext.runAs("bob",() -> assertThat(report(2)).isNotNull()));
        }
    }

    @Test void slowProviderCannotHoldUpSchedulingOrTheImmediatelyDurableRulesReport() throws Exception {
        insert(1, "ann", "DEMO", "HOLD_REVIEW");
        allow();
        var begun = new CountDownLatch(1);
        var permit = new CountDownLatch(1);
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString())).thenAnswer(call -> {
            begun.countDown();
            if (!permit.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("stuck test");
            return answer(true);
        });
        var worker = worker(demo, true, GRANTS, 3500);
        worker.schedule();
        try {
            assertThat(begun.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(report(1).path("mode").asText()).isEqualTo("RULES");
            insert(2, "bob", "DEMO", "PREPARED");
            worker.schedule();
            await().atMost(1, TimeUnit.SECONDS).untilAsserted(() ->
                    AuthUserContext.runAs("bob", () -> assertThat(report(2)).isNotNull()));
        } finally { permit.countDown(); }
        expect(1, "VALID");
        assertThat(report(1).at("/ai/holdingDissent").asBoolean()).isTrue();
        assertThat(report(1).path("mode").asText()).isEqualTo("AI");
        assertThat(report(1).toString()).doesNotContain("offline-placeholder", ENDPOINT, "sensitive");
        verify(ai, never()).completeJson(anyString(), anyString());
    }

    @Test void timeoutCannotBeReplacedByLateResultOrBilledAgainAfterRestart() {
        insert(1, "ann", "DEMO", "PREPARED");
        allow();
        var late = new CountDownLatch(1);
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString())).thenAnswer(call -> {
            try { late.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { /* late reply */ }
            return answer(false);
        });
        worker(demo, true, GRANTS, 150).drain();
        expect(1, "TIMEOUT");
        late.countDown();
        worker(store(TradingMode.DEMO), true, GRANTS, 500).drain();
        assertThat(report(1).path("mode").asText()).isEqualTo("RULES");
        verify(ai, times(1)).completeResearchJson(eq(runtime), anyString(), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"PREPARED", "HOLD_REVIEW"})
    void prioritizeActiveDecisionsForModelWithoutSkippingOlderRejectionReports(String stage) throws Exception {
        for (int i=1; i<=32; i++) insert(i, "ann", "DEMO", "REJECTED");
        insert(33, "ann", "DEMO", stage);
        allow();
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString())).thenReturn(answer(false).put("order","denied"));
        var worker = worker(demo, true, GRANTS, 2000);
        worker.drain();
        expect(33, "INVALID");
        expect(1, "RATE_LIMITED");
        worker.drain();
        expect(32, "RATE_LIMITED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_research_report", Integer.class)).isEqualTo(33);
    }

    @Test void twoWorkersAndRepeatedEventsCannotSpendTwoModelAttemptsInTheSameWindow() throws Exception {
        insert(1, "ann", "DEMO", "PREPARED");
        insert(2, "ann", "DEMO", "REJECTED");
        allow();
        var attempts = new AtomicInteger();
        when(ai.completeResearchJson(eq(runtime), anyString(), anyString())).thenAnswer(call -> {
            attempts.incrementAndGet();
            return answer(false).put("order", "denied");
        });
        var a = worker(demo, true, GRANTS, 2000);
        var b = worker(store(TradingMode.DEMO), true, GRANTS, 2000);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(a::drain);
            var second = pool.submit(b::drain);
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        await().atMost(4, TimeUnit.SECONDS).untilAsserted(() -> AuthUserContext.runAs("ann", () ->
                assertThat(demo.forEvents(List.of(1L, 2L)).values()).extracting(n -> n.at("/ai/status").asText())
                        .containsExactlyInAnyOrder("INVALID", "RATE_LIMITED")));
        assertThat(attempts.get()).isOne();
        assertThat(report(1).toString() + report(2).toString()).doesNotContain("denied", "offline-placeholder");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_research_report", Integer.class)).isEqualTo(2);
    }
}

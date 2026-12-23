package com.example.quant.agent.platform;

import com.example.quant.account.JpaOkxCredentialRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionSpan;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.TimingStore;
import com.example.quant.config.TradingProperties;
import com.example.quant.agent.journal.DecisionTrace;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolEventDispatchTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private static final BigDecimal PRICE = BigDecimal.valueOf(100);
    private final Instant now = Instant.parse("2026-11-19T12:00:02Z");
    private final AtomicReference<Instant> clock = new AtomicReference<>(now);
    private final InMemoryMarketStateStore store = new InMemoryMarketStateStore(clock::get);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final TradingAgentRepository agents = mock(TradingAgentRepository.class);
    private final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    private final SingleSymbolProgramDecision program = mock(SingleSymbolProgramDecision.class);
    private final JpaOkxCredentialRepository bindings = mock(JpaOkxCredentialRepository.class);
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final TradingAgentEntity agent = agent(1, "alpha", TradingAgentRunMode.PAPER);
    private final CountDownLatch evaluated = new CountDownLatch(1);
    private final AtomicReference<Thread> evaluator = new AtomicReference<>();
    private final AtomicReference<String> owner = new AtomicReference<>();
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private final LinkedBlockingQueue<String> finished = new LinkedBlockingQueue<>();
    private SingleSymbolRealtimeTradingEngine engine;

    static TradingAgentEntity agent(long id, String owner, TradingAgentRunMode mode) {
        var a = new TradingAgentEntity();
        a.setId(id); a.setUserName(owner); a.setMode(TradingAgentMode.SINGLE_SYMBOL);
        a.setActiveSymbol(SYMBOL); a.setRunMode(mode); a.setMaxLeverage(5);
        a.setStatus(TradingAgentStatus.RUNNING); a.setAllocatedBudgetUsdt(PRICE);
        return a;
    }

    @BeforeEach void setup() {
        var settings = new SingleSymbolProperties();
        settings.setEnabled(true); settings.setAllowedTradingMode(TradingMode.DEMO);
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        when(agents.findById(1L)).thenReturn(Optional.of(agent));
        when(agents.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL)).thenReturn(List.of(agent));
        when(bindings.activeBindingIds("alpha")).thenReturn(List.of(7L));
        var runs = mock(AgentRunRepository.class);
        when(runs.save(any())).thenAnswer(i -> i.getArgument(0));
        when(program.evaluate(any(), any(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            evaluator.set(Thread.currentThread());
            owner.set(AuthUserContext.currentUsername().orElseThrow());
            evaluated.countDown();
            return new SingleSymbolProgramDecision.Decision("LONG", null, "rule", false, false, false, 1);
        });
        engine = new SingleSymbolRealtimeTradingEngine(agents, runs, store, gateway, s -> new OkxInstrumentRules(
                SYMBOL, BigDecimal.ONE, "ETH", new BigDecimal(".01"), new BigDecimal(".01"), new BigDecimal(".01"), 100),
                () -> OkxPositionMode.NET, null, rest, settings, null, new ObjectMapper(), new ExitPolicyResolver());
        engine.configureLedger(trades);
        engine.configureProgram(program);
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner, Long id,
                                                         String symbol, boolean protection) {
                return () -> finished.add(event.cause() + (protection ? "-protect" : "-entry"));
            }
        });
        for (int i=5; i>0; i--) {
            var open=now.minusSeconds(12 + 60L*i);
            store.accept(new MarketEvent.CandleEvent(SYMBOL,"1m",open,PRICE,PRICE,PRICE,PRICE,BigDecimal.ONE,
                    true,open.plusSeconds(60),open.plusSeconds(60)));
        }
        store.accept(new MarketEvent.BookEvent(SYMBOL,List.of(new MarketEvent.BookLevel(PRICE,BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(PRICE,BigDecimal.TEN)),1L,now,now));
    }

    @AfterEach void close() { engine.shutdownDispatch(); }

    MarketEvent.TickEvent tick(Instant at) {
        return new MarketEvent.TickEvent(SYMBOL,PRICE,PRICE,PRICE,BigDecimal.ONE,at,at);
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void overflowPreservesMarkAndExecutionExtremesSeparately(boolean markWider) throws Exception {
        var running = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var processed = new LinkedBlockingQueue<String>();
        try (var dispatch = new SingleSymbolEventDispatch(pulse, bindings, work -> {
            var event = work.trigger().event();
            if (event == null) {
                running.countDown();
                await(blocked);
            } else {
                processed.add(work.trigger().cause() + "/" + SingleSymbolEventDispatch.price(event));
            }
        })) {
            dispatch.refresh(List.of(agent), now);
            assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
            pulse.market(tick(now));
            int mark = markWider ? 10 : 2;
            int trade = markWider ? 2 : 10;
            for (int sign : new int[] {-1, 1}) {
                var at = now.plusMillis(3 + sign);
                pulse.market(new MarketEvent.MarkEvent(SYMBOL, BigDecimal.valueOf(100 + sign * mark), at, at));
                at = at.plusMillis(1);
                pulse.market(new MarketEvent.TradeEvent(SYMBOL, "id" + sign, "buy",
                        BigDecimal.valueOf(100 + sign * trade), BigDecimal.ONE, at, at));
            }
            for (int i = 10; i < 100; i++) pulse.market(tick(now.plusMillis(i)));
            blocked.countDown();
            var seen = new ArrayList<String>();
            for (int i = 0; i < 32; i++) seen.add(processed.poll(2, TimeUnit.SECONDS));
            assertThat(seen).doesNotContainNull().contains("MARK/" + (100 - mark), "MARK/" + (100 + mark),
                    "TRADE/" + (100 - trade), "TRADE/" + (100 + trade));
        } finally {
            blocked.countDown();
        }
    }

    private static SingleSymbolProgramDecision.Decision directionResult(String skip) {
        return new SingleSymbolProgramDecision.Decision(skip == null ? "LONG" : null, skip, "rule", false, false, false, 1);
    }

    @ParameterizedTest
    @ValueSource(strings={"SKIP_OVEREXTENDED", "SKIP_CHOP_REGIME", "SKIP_WEAK_GAP", "SKIP_COUNTER_4H",
            "SKIP_NO_SETUP", "SKIP_BTC_ANCHOR", "SKIP_COUNTER_TREND", "SKIP_MID_RANGE",
            "SKIP_FLOW_DIVERGENCE", "SKIP_LOW_CONFLUENCE"})
    void unqualifiedMarketObservationCannotConsumeTheNextOriginalTimerOpportunity(String reason) throws Exception {
        var due = now.plusMillis(45);
        agent.setNextTradeAt(due);
        register();
        var journal = SingleSymbolBenchmarkFixture.benchmarkJournal(TradingMode.DEMO);
        org.springframework.test.util.ReflectionTestUtils.setField(engine,"journal",journal);
        when(agents.displayMarketScreen(eq(1L),eq("alpha"),eq(SYMBOL),eq(0L),eq(reason),anyString()))
                .thenReturn(1);
        doReturn(directionResult(reason), directionResult(null)).when(program)
                .evaluate(any(), any(), any(), any(), any(), any(), any());
        clock.set(now.plusMillis(51));
        var first = tick(clock.get());
        store.accept(first);
        pulse.market(first);
        assertThat(completed()).isEqualTo("TICK-entry");
        assertThat(agent.getLastDecision()).isEqualTo(reason);
        assertThat(agent.getNextTradeAt()).isEqualTo(due);
        assertThat(agent.getLastRunAt()).isNull();
        assertThat(agent.getActivePositionSide()).isNull();
        var history = AuthUserContext.callAs("alpha",() -> journal.timeline(null, 20));
        assertThat(history).anyMatch(r -> reason.equals(r.reason()) && "REJECTED".equals(r.stage())
                && "MARKET_SCREEN".equals(r.facts().at("/steps/0/stage").asText()));
        clock.set(now.plusSeconds(2));
        store.accept(tick(clock.get()));
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-entry");
        assertThat(agent.getLastDecision()).isEqualTo("OPEN_LONG");
        verify(program,times(2)).evaluate(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @ValueSource(strings={"TIMER", "MANUAL", "SKIP_DIRECTION_AUDIT_UNAVAILABLE", "SKIP_NEWS_VETO",
            "SKIP_EXIT_PLAN", "SKIP_ENTRY_RISK", "SKIP_UNKNOWN"})
    void regularDecisionsAndNonMarketFailuresStillSetTheWholeMinute(String cause) throws Exception {
        boolean manual = "MANUAL".equals(cause), timer = "TIMER".equals(cause);
        agent.setNextTradeAt(now.plusMillis(40));
        register();
        String reason = manual || timer ? "SKIP_OVEREXTENDED" : cause;
        doReturn(directionResult(reason), directionResult(null)).when(program)
                .evaluate(any(), any(), any(), any(), any(), any(), any());
        var at = now.plusSeconds(2);
        clock.set(at);
        var first = tick(at);
        store.accept(first);
        if (manual) {
            assertThat(engine.processAgent(agent.getId(), true).getDecision()).isEqualTo(reason);
            assertThat(completed()).isEqualTo("MANUAL-entry");
        } else {
            if (timer) engine.tick(); else pulse.market(first);
            assertThat(completed()).isEqualTo(timer ? "TIMER-entry" : "TICK-entry");
        }
        assertThat(agent.getNextTradeAt()).isEqualTo(at.plusSeconds(60));
        assertThat(agent.getLastRunAt()).isEqualTo(at);
        clock.set(at.plusMillis(999));
        var second = tick(clock.get());
        store.accept(second);
        pulse.market(second);
        assertThat(completed()).isEqualTo("TICK-entry");
        assertThat(agent.getLastDecision()).isEqualTo(reason);
        verify(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @ValueSource(strings={"event","timer","paused","hotUpdate","restarted","rebound"})
    void previewCannotInvalidateQueuedEvaluationOrReviveRevokedAuthority(String change) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        boolean revoked = !"event".equals(change) && !"timer".equals(change);
        agent.setNextTradeAt(now.plusMillis(45));
        if ("rebound".equals(change)) agent.setRunMode(TradingAgentRunMode.AUTO);
        when(agents.save(agent)).thenAnswer(i -> {
            agent.setRevision(agent.getRevision()+1);
            return agent;
        });
        doAnswer(i -> {
            if (calls.incrementAndGet() == 1) {
                started.countDown();
                await(release);
                return directionResult("SKIP_OVEREXTENDED");
            }
            return directionResult(null);
        }).when(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        register();
        clock.set(now.plusMillis(51));
        var early = tick(clock.get());
        store.accept(early);
        pulse.market(early);
        try {
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            clock.set(now.plusMillis("timer".equals(change) ? 2000 : 91));
            var ready = tick(clock.get());
            store.accept(ready);
            if ("timer".equals(change)) engine.tick(); else pulse.market(ready);
            switch (change) {
                case "hotUpdate" -> agent.setVersionNo(2);
                case "paused" -> agent.setStatus(TradingAgentStatus.PAUSED);
                case "restarted" -> agent.setRevision(2);
                case "rebound" -> when(bindings.activeBindingIds("alpha")).thenReturn(List.of(8L));
            }
        } finally {
            release.countDown();
        }
        assertThat(completed()).isEqualTo("TICK-entry");
        assertThat(completed()).isEqualTo("timer".equals(change) ? "TIMER-entry" : "TICK-entry");
        assertThat(calls).hasValue(revoked ? 1 : 2);
        if (revoked) assertThat(agent.getActivePositionSide()).isNull();
        else assertThat(agent.getLastDecision()).isEqualTo("OPEN_LONG");
        verifyNoInteractions(gateway);
    }

    @Test void asynchronousPreviewHasItsOwnOutcomeAndKeepsTheRejectionReason() throws Exception {
        agent.setNextTradeAt(now.plusMillis(35));
        register();
        var settings=new TradingProperties(TradingMode.DEMO,true,60,false);
        try (var telemetry=new ExecutionTelemetry(pulse,settings,mock(TimingStore.class))) {
            doReturn(directionResult("SKIP_OVEREXTENDED")).when(program)
                    .evaluate(any(),any(),any(),any(),any(),any(),any());
            clock.set(now.plusMillis(55));
            var early=tick(clock.get());
            store.accept(early);
            pulse.market(early);
            long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            var report=telemetry.snapshot("alpha",null);
            while (report.traces().isEmpty() && System.nanoTime()<limit) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                report=telemetry.snapshot("alpha",null);
            }
            assertThat(report.traces()).singleElement().satisfies(trace -> {
                assertThat(trace.status()).isEqualTo("SCREENED");
                assertThat(trace.reason()).isEqualTo("SKIP_OVEREXTENDED");
                assertThat(trace.source()).isEqualTo("SIMULATED");
                assertThat(trace.timestamps()).containsKeys("decisionCompletedAt")
                        .doesNotContainKeys("riskStartedAt","orderSubmittedAt","riskApprovedAt");
            });
            assertThat(report.counters()).containsEntry("single_market_screen",1L)
                    .containsEntry("risk_rejected",0L).containsEntry("missed",0L);
            verifyNoInteractions(gateway);
        }
    }

    @Test void projectionConflictCannotOverwriteNewerDisplayEvenInTheLocalSnapshot() throws Exception {
        agent.setLastDecision("PRIOR");
        agent.setLastSummary("unchanged");
        agent.setNextTradeAt(now.plusMillis(10));
        register();
        doReturn(directionResult("SKIP_OVEREXTENDED")).when(program)
                .evaluate(any(), any(), any(), any(), any(), any(), any());
        when(agents.displayMarketScreen(anyLong(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(0);
        clock.set(now.plusMillis(15));
        var early = tick(clock.get());
        store.accept(early);
        pulse.market(early);
        assertThat(completed()).isEqualTo("TICK-entry");
        verify(agents).displayMarketScreen(eq(1L),eq("alpha"),eq(SYMBOL),eq(0L),eq("SKIP_OVEREXTENDED"),anyString());
        assertThat(agent.getLastDecision()).isEqualTo("PRIOR");
        assertThat(agent.getLastSummary()).isEqualTo("unchanged");
        assertThat(agent.getNextTradeAt()).isEqualTo(now.plusMillis(10));
        verify(agents,never()).save(agent);
        verifyNoInteractions(gateway);
    }

    @Test void makerDeadlineAndReportsProceedWhileBothOrdinaryProtectionWorkersAreBusy() throws Exception {
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var seen = new LinkedBlockingQueue<String>();
        var first = agent(21, "holding-1", TradingAgentRunMode.PAPER);
        var second = agent(22, "holding-2", TradingAgentRunMode.PAPER);
        first.setPendingEntryJson("held");
        second.setPendingEntryJson("held");
        try (var dispatch = new SingleSymbolEventDispatch(pulse, bindings, work -> {
            if ("TIMER".equals(work.trigger().cause()) && work.protection()) {
                occupied.countDown();
                await(release);
            } else if (work.protection()) {
                seen.add(work.trigger().cause());
            }
        })) {
            dispatch.refresh(List.of(first, second, agent), now);
            assertThat(occupied.await(2, TimeUnit.SECONDS)).isTrue();
            dispatch.maker(agent, System.currentTimeMillis() + 50);
            assertThat(seen.poll(1, TimeUnit.SECONDS)).isEqualTo("MAKER");
            pulse.account("alpha", SYMBOL, "ORDER", now, now);
            assertThat(seen.poll(1, TimeUnit.SECONDS)).isEqualTo("ORDER");
            pulse.account("alpha", SYMBOL, "FILL", now, now);
            assertThat(seen.poll(1, TimeUnit.SECONDS)).isEqualTo("FILL");
            assertThat(occupied.getCount()).isZero();
            assertThat(release.getCount()).isOne();
        } finally {
            release.countDown();
        }
    }

    @Test void aNewPriceReachesTheRealEngineOffThePublishingThreadBeforeTheNextTimer() throws Exception {
        var publisher=Thread.currentThread();
        register();
        verify(rest).publicGet(contains("market/ticker"));
        var event=tick(now);
        store.accept(event);
        pulse.market(event);
        assertThat(evaluated.await(1,TimeUnit.SECONDS)).isTrue();
        assertThat(completed()).isEqualTo("TICK-entry");
        assertThat(agent.getLastDecision()).isEqualTo("OPEN_LONG");
        assertThat(evaluator.get()).isNotEqualTo(publisher);
        assertThat(owner.get()).isEqualTo("alpha");
        assertThat(AuthUserContext.currentUsername()).isEmpty();
        verifyNoInteractions(gateway);
    }

    private String completed() throws InterruptedException {
        return finished.poll(2, TimeUnit.SECONDS);
    }

    private void register() throws InterruptedException {
        engine.configureDispatch(pulse, bindings);
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-entry");
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision","version","mode","owner","symbol","binding","missing","ambiguous",
            "paused","cooldown","future","expired","disconnected","staleArrival","signalTtl"})
    void queuedWorkCannotOutliveItsAccountAgentOrMarket(String change) throws Exception {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        if ("signalTtl".equals(change)) agent.setSignalTtlSeconds(1);
        var inLock = new AtomicBoolean();
        var lock = mock(SingleSymbolAccountLock.class);
        doAnswer(i -> {
            inLock.set(true);
            try { return i.<Supplier<?>>getArgument(1).get(); }
            finally { inLock.set(false); }
        }).when(lock).run(eq("alpha"),any());
        engine.configureProtection(null,lock,null);
        register();
        var lookup = new AtomicReference<Boolean>();
        var event = tick(now);
        switch (change) {
            case "revision" -> agent.setRevision(10);
            case "version" -> agent.setVersionNo(9);
            case "mode" -> agent.setRunMode(TradingAgentRunMode.PAPER);
            case "owner" -> agent.setUserName("other");
            case "symbol" -> agent.setActiveSymbol("BTC-USDT-SWAP");
            case "binding", "missing", "ambiguous" -> when(bindings.activeBindingIds("alpha")).thenAnswer(i -> {
                lookup.set(inLock.get());
                return switch(change) {
                    case "binding" -> List.of(8L);
                    case "missing" -> List.of();
                    default -> List.of(7L,8L);
                };
            });
            case "paused" -> agent.setStatus(TradingAgentStatus.PAUSED);
            case "cooldown" -> agent.setNextTradeAt(now.plusSeconds(30));
            case "future" -> event = tick(now.plusMillis(1));
            case "expired" -> event = tick(now.minusMillis(5001));
            case "signalTtl" -> event = tick(now.minusMillis(1001));
            case "disconnected" -> pulse.marketTrust(SYMBOL,false,"GAP");
        }
        store.accept(tick(now)); // a newer quote cannot revive an old event
        pulse.market(event,System.nanoTime() - ("staleArrival".equals(change) ? TimeUnit.SECONDS.toNanos(6) : 0));
        assertThat(completed()).isEqualTo("TICK-entry");
        if (List.of("binding","missing","ambiguous").contains(change)) assertThat(lookup.get()).isTrue();
        verifyNoInteractions(program,gateway);
        verify(trades,never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ORDER","FILL","POSITION","BALANCE","RESYNC"})
    void privateWakeupNeverOpensFromAnOtherwiseValidFlatAccount(String cause) throws Exception {
        register();
        store.accept(tick(now));
        pulse.account("alpha", null, cause, now, now);
        assertThat(completed()).isEqualTo(cause + "-protect");
        assertThat(agent.getActivePositionSide()).isNull();
        verifyNoInteractions(program,gateway);
        verify(trades,never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"marketGap","clockExpiry","priceJump","shutdown","reconnect"})
    void conditionsAreRecheckedAfterStrategyEvaluation(String failure) throws Exception {
        register();
        doAnswer(i -> {
            switch(failure) {
                case "marketGap" -> pulse.marketTrust(SYMBOL,false,"STALE");
                case "reconnect" -> {
                    pulse.marketTrust(SYMBOL,false,"GAP");
                    pulse.marketTrust(SYMBOL,true,null);
                }
                case "shutdown" -> engine.shutdownDispatch();
                case "clockExpiry" -> clock.set(now.plusMillis(5001));
                case "priceJump" -> {
                    clock.set(now.plusMillis(50));
                    store.accept(new MarketEvent.TickEvent(SYMBOL,BigDecimal.valueOf(110),PRICE,PRICE,
                            BigDecimal.TEN,clock.get(),clock.get()));
                }
            }
            return new SingleSymbolProgramDecision.Decision("LONG",null,"rule",false,false,false,1);
        }).when(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        store.accept(tick(now)); pulse.market(tick(now));
        assertThat(completed()).isEqualTo("TICK-entry");
        verify(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(gateway);
        assertThat(agent.getActivePositionSide()).isNull();
        verify(trades,never()).save(any());
    }

    @Test void pausedMakerUsesItsOriginalDeadlineAndReconcilesEvenWhenMarketIsUntrusted() throws Exception {
        var json=new ObjectMapper();
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.PAUSED);
        long book=System.currentTimeMillis()-9250;
        var intent=new SingleSymbolLiveEntry.Intent("SSmaker",SYMBOL,"long",5,BigDecimal.ONE,PRICE,
                BigDecimal.valueOf(102),BigDecimal.valueOf(98),null,"rule",null,
                new ExitPolicyResolver().resolve(agent,SYMBOL).toJson(),"DEMO",book,book,PRICE);
        agent.setPendingEntryJson(json.writeValueAsString(intent));
        var canceled = new AtomicBoolean();
        when(gateway.queryOrder(any())).thenAnswer(i -> json.valueToTree(Map.of("code","0","data",List.of(
                Map.of("ordId","123","clOrdId","SSmaker","instId",SYMBOL,"state",canceled.get()?"canceled":"live",
                    "accFillSz","0")))));
        var canceledAt = new AtomicReference<Long>();
        when(gateway.cancelOrder(any())).thenAnswer(i -> {
            canceledAt.set(System.currentTimeMillis());
            canceled.set(true);
            return json.createObjectNode().put("code","0");
        });
        pulse.marketTrust(SYMBOL,false,"GAP");
        engine.configureDispatch(pulse,bindings);
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-protect");
        assertThat(agent.getPendingEntryJson()).isNotNull();
        assertThat(canceled.get()).isFalse();
        assertThat(completed()).isEqualTo("MAKER-protect");
        assertThat(canceledAt.get()).isGreaterThanOrEqualTo(book + 10_000);
        assertThat(agent.getPendingEntryJson()).isNull();
        assertThat(agent.getLastDecision()).isEqualTo("MAKER_TIMEOUT_CANCELLED");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        verify(gateway).cancelOrder(Map.of("instId",SYMBOL,"clOrdId","SSmaker"));
        verify(gateway,never()).placeOrder(any(),any());
        verifyNoInteractions(program,bindings);
    }

    @Test void independentProtectionPoolAndPerAccountSerializationSurviveBlockedEntries() throws Exception {
        var entries = new CountDownLatch(4);
        var blocked = new CountDownLatch(1);
        var outside = new CountDownLatch(1);
        var completed = new LinkedBlockingQueue<String>();
        var owners = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var concurrent = new AtomicBoolean();
        var agents = new ArrayList<TradingAgentEntity>();
        for (int i = 1; i <= 5; i++) agents.add(agent(i, "owner-"+i, TradingAgentRunMode.PAPER));
        agents.add(agent(6, "owner-1", TradingAgentRunMode.PAPER));
        try (var dispatch = new SingleSymbolEventDispatch(pulse,bindings,work -> {
            var user = work.route().owner();
            if (!owners.add(user)) concurrent.set(true);
            try {
                if (work.protection() && user.equals("owner-5")) outside.countDown();
                if (work.route().id() <= 4 && !work.protection()) {
                    entries.countDown();
                    await(blocked);
                }
                if (user.equals("owner-1")) completed.add(work.route().id()+"/"+work.trigger().cause());
            } finally {
                owners.remove(user);
            }
        })) {
            dispatch.refresh(agents,now);
            assertThat(entries.await(2,TimeUnit.SECONDS)).isTrue();
            pulse.account("owner-1", SYMBOL, "FILL", now, now);
            pulse.account("owner-5", SYMBOL, "POSITION", now, now);
            assertThat(outside.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(completed).isEmpty();
            blocked.countDown();
            assertThat(completed.poll(2,TimeUnit.SECONDS)).isEqualTo("1/TIMER");
            assertThat(List.of(completed.poll(2,TimeUnit.SECONDS),completed.poll(2,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("1/FILL","6/FILL");
            assertThat(completed.poll(2,TimeUnit.SECONDS)).isEqualTo("6/TIMER");
            assertThat(concurrent.get()).isFalse();
        } finally {
            blocked.countDown();
        }
    }

    @Test void overflowKeepsBreakoutExtremesAndUrgentPrivateWakeupsOutsideTheEntryQueue() throws Exception {
        var running = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var processed = new LinkedBlockingQueue<String>();
        var maxPending = new AtomicInteger();
        var coalesced = new AtomicInteger();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void queue(String name, int active, int size, int capacity) {
                if ("single_entry".equals(name)) maxPending.accumulateAndGet(size, Math::max);
            }
            @Override public void count(String code) {
                if (code.endsWith("_coalesced")) coalesced.incrementAndGet();
            }
        });
        try (var dispatch = new SingleSymbolEventDispatch(pulse,bindings,work -> {
            if ("TIMER".equals(work.trigger().cause())) {
                running.countDown();
                await(blocked);
                return;
            }
            var price=SingleSymbolEventDispatch.price(work.trigger().event());
            processed.add(price==null ? work.trigger().cause() : price.toPlainString());
        })) {
            dispatch.refresh(List.of(agent),now);
            assertThat(running.await(2,TimeUnit.SECONDS)).isTrue();
            for (int i=0;i<200;i++) {
                var px=BigDecimal.valueOf(i == 4 ? 108 : i == 117 ? 88 : i == 199 ? 102 : 100);
                var at=now.plusMillis(i);
                pulse.market(new MarketEvent.TickEvent(SYMBOL,px,px,px,BigDecimal.TEN,at,at));
            }
            pulse.account("alpha",SYMBOL,"FILL",now,now);
            assertThat(maxPending.get()).isBetween(4,32);
            assertThat(coalesced.get()).isEqualTo(200-maxPending.get());
            blocked.countDown();
            assertThat(processed.poll(2,TimeUnit.SECONDS)).isEqualTo("FILL");
            var prices = new ArrayList<String>();
            for (int i=0; i<maxPending.get(); i++) prices.add(processed.poll(2,TimeUnit.SECONDS));
            assertThat(prices).doesNotContainNull().contains("108","88");
            assertThat(prices.get(0)).isEqualTo("100");
            assertThat(prices.get(prices.size()-1)).isEqualTo("102");
        } finally {
            blocked.countDown();
        }
    }

    @Test void aContendedAccountLockRetriesOffSocketWithoutAdmittingADuplicate() throws Exception {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        var lock=mock(SingleSymbolAccountLock.class);
        var attempts=new AtomicInteger();
        var confirmations=new AtomicInteger();
        doAnswer(i -> {
            if (evaluated.getCount() > 0) {
                if (attempts.incrementAndGet() == 1) return null;
            } else confirmations.incrementAndGet();
            return i.<Supplier<?>>getArgument(1).get();
        }).when(lock).run(eq("alpha"),any());
        engine.configureProtection(null,lock,null);
        store.accept(tick(now));
        engine.configureDispatch(pulse,bindings);
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-entry");
        assertThat(completed()).isEqualTo("TIMER-entry");
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(confirmations.get()).isEqualTo(1);
        verify(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(gateway);
    }

    private static void await(CountDownLatch gate) {
        try {
            if (!gate.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("test gate timeout");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test void repeatedBalanceUpdatesCannotEvictAFillOrMakerDeadline() throws Exception {
        var running=new CountDownLatch(1);
        var blocked=new CountDownLatch(1);
        var urgent=new CountDownLatch(2);
        var seen=new LinkedBlockingQueue<String>();
        agent.setPendingEntryJson("held");
        try (var dispatch = new SingleSymbolEventDispatch(pulse,bindings,work -> {
            String cause = work.trigger().cause();
            if ("TIMER".equals(cause)) {
                running.countDown();
                await(blocked);
            }
            if ("FILL".equals(cause) || "MAKER".equals(cause)) {
                seen.add(cause);
                urgent.countDown();
            }
        })) {
            dispatch.refresh(List.of(agent),now);
            assertThat(running.await(2,TimeUnit.SECONDS)).isTrue();
            for (int i=0; i<50; i++) pulse.account("alpha", SYMBOL, "BALANCE", now, now);
            pulse.account("alpha",SYMBOL,"FILL",now,now);
            dispatch.maker(agent, System.currentTimeMillis()+50);
            blocked.countDown();
            assertThat(urgent.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(seen).containsExactlyInAnyOrder("FILL","MAKER");
        } finally {
            blocked.countDown();
        }
    }

    @Test void pausedPartialMakerFillIsProtectedImmediatelyAndKeepsItsRemainder() throws Exception {
        var json=new ObjectMapper();
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.PAUSED);
        long book=System.currentTimeMillis();
        var intent=new SingleSymbolLiveEntry.Intent("SSpartial",SYMBOL,"long",5,BigDecimal.ONE,PRICE,
                BigDecimal.valueOf(102),BigDecimal.valueOf(98),null,"rule",null,
                new ExitPolicyResolver().resolve(agent,SYMBOL).toJson(),"DEMO",book,book,PRICE);
        agent.setPendingEntryJson(json.writeValueAsString(intent));
        when(gateway.queryOrder(any())).thenAnswer(i -> json.valueToTree(Map.of("code","0","data",List.of(
                Map.of("ordId","123","clOrdId","SSpartial","instId",SYMBOL,"state","partially_filled",
                    "accFillSz","0.5","avgPx","100","fee","-0.025","feeCcy","USDT")))));
        var protection=mock(SingleSymbolProtectionService.class);
        engine.configureProtection(protection,null,null);
        pulse.marketTrust(SYMBOL,false,"GAP");
        engine.configureDispatch(pulse,bindings);
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-protect");
        verify(protection).reconcile(agent,SYMBOL);
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        assertThat(agent.getActiveContractSize()).isEqualByComparingTo("0.5");
        assertThat(agent.getPendingEntryJson()).isEqualTo(json.writeValueAsString(intent));
        verify(gateway,never()).placeOrder(any(),any());
        verifyNoInteractions(program,bindings);
    }

    @Test void measuredPaperStrategyPublishesTimingsWithoutAnExchangeSubmission() throws Exception {
        var storeForTiming=mock(com.example.quant.latency.TimingStore.class);
        var settings=new com.example.quant.config.TradingProperties(TradingMode.DEMO,true,60,false);
        try (var telemetry=new com.example.quant.latency.ExecutionTelemetry(pulse,settings,storeForTiming)) {
            engine.configureDispatch(pulse,bindings);
            store.accept(tick(now)); engine.tick();
            assertThat(evaluated.await(2,TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            var data = telemetry.snapshot("alpha",null);
            while (data.traces().isEmpty() && System.nanoTime()<deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                data=telemetry.snapshot("alpha",null);
            }
            assertThat(data.traces()).hasSize(1);
            var trace = data.traces().get(0);
            assertThat(trace.source()).isEqualTo("SIMULATED");
            assertThat(trace.status()).isEqualTo("SIMULATED");
            assertThat(trace.stages()).containsKeys("queue_wait","features","trigger_evaluation","strategy");
            assertThat(trace.timestamps()).containsKeys("signalDetectedAt","signalExpiresAt","signalEvaluatedAt",
                    "decisionCompletedAt").doesNotContainKeys("orderSubmittedAt","exchangeAcknowledgedAt");
            assertThat(trace.timestamps().get("signalExpiresAt")).isEqualTo(now.plusSeconds(agent.getSignalTtlSeconds()));
            verifyNoInteractions(gateway);
        }
    }

    @Test void committedWarmupRevisionAppliesOnlyToLaterEventsAndCannotAuthorizeAlreadyQueuedWork() throws Exception {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        register();
        var saving = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        when(agents.save(agent)).thenAnswer(i -> {
            saving.countDown();
            await(commit);
            agent.setRevision(agent.getRevision() + 1);
            return agent;
        });
        doReturn(new SingleSymbolProgramDecision.Decision(null, "SKIP_NO_SETUP", "fixture", false, false, false, 1))
                .when(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        clock.set(now.plusSeconds(11)); // the original book expired, the last minute and new tick remain valid
        var event = tick(clock.get());
        store.accept(event);
        pulse.market(event);
        try {
            assertThat(saving.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(agent.getLastDecision()).isEqualTo("WARMUP_WAITING");
            var book = new MarketEvent.BookEvent(SYMBOL, List.of(new MarketEvent.BookLevel(PRICE, PRICE)),
                    List.of(new MarketEvent.BookLevel(PRICE, PRICE)), 2L, clock.get(), clock.get());
            store.accept(book);
            pulse.market(book);
        } finally {
            commit.countDown();
        }
        assertThat(completed()).isEqualTo("TICK-entry");
        assertThat(completed()).isEqualTo("BOOK-entry");
        verifyNoInteractions(program, gateway);
        pulse.market(tick(clock.get()));
        assertThat(completed()).isEqualTo("TICK-entry");
        verify(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @ValueSource(strings={"pause","binding","revision","expiry","reconnect","same","contended"})
    void confirmationRechecksAuthorityUnderANewLockWithoutReevaluatingTheSignal(String change) throws Exception {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        new ExitPolicyResolver().setOverrides(agent, SYMBOL, Map.of("rPct", "1.5"));
        register();
        var identity = new AtomicReference<String>();
        var trace = new AtomicReference<String>();
        var inLock = new AtomicBoolean();
        var acquisitions = new AtomicInteger();
        var lock = mock(SingleSymbolAccountLock.class);
        doAnswer(i -> {
            int attempt = acquisitions.incrementAndGet();
            if (attempt == 2) {
                switch (change) {
                    case "pause" -> agent.setStatus(TradingAgentStatus.PAUSED);
                    case "binding" -> when(bindings.activeBindingIds("alpha")).thenReturn(List.of(8L));
                    case "revision" -> agent.setRevision(10);
                    case "expiry" -> clock.set(now.plusSeconds(6));
                    case "reconnect" -> { pulse.marketTrust(SYMBOL,false,"GAP"); pulse.marketTrust(SYMBOL,true,null); }
                    case "contended" -> { return null; }
                }
            }
            inLock.set(true);
            try { return i.<Supplier<?>>getArgument(1).get(); }
            finally { inLock.set(false); }
        }).when(lock).run(eq("alpha"), any());
        engine.configureProtection(null,lock,null);
        doAnswer(i -> {
            var t = com.example.quant.agent.journal.DecisionTrace.current();
            com.example.quant.agent.journal.DecisionTrace.signal(Map.of("at",now,"candidate","LONG"));
            identity.set(t.id()+"/"+t.scan()+"/"+t.signal().get("at"));
            return new SingleSymbolProgramDecision.Decision("LONG",null,"rule",false,false,false,1);
        }).when(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        var accounts = mock(com.example.quant.account.AccountSnapshotService.class);
        when(accounts.summary()).thenAnswer(i -> {
            var t = com.example.quant.agent.journal.DecisionTrace.current();
            if (inLock.get()) trace.set(t.id()+"/"+t.scan()+"/"+t.signal().get("at"));
            clock.set(now.plusSeconds(6)); // expire before the first external order action
            return null;
        });
        engine.configureAccountSnapshot(accounts);
        store.accept(tick(now));
        pulse.market(tick(now));
        assertThat(completed()).isEqualTo("TICK-entry");
        verify(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        assertThat(acquisitions.get()).isEqualTo("contended".equals(change) ? 3 : 2);
        if (change.equals("same") || change.equals("contended")) assertThat(trace.get()).isNotNull().isEqualTo(identity.get());
        else verifyNoInteractions(accounts);
        verifyNoInteractions(gateway);
        verify(trades,never()).save(any());
    }

    @Test void shutdownWhileAwaitingConfirmationClosesOneSpanAndCannotSubmit() throws Exception {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        new ExitPolicyResolver().setOverrides(agent, SYMBOL, Map.of("rPct","1.5"));
        var stopped = new AtomicBoolean();
        var closed = new CountDownLatch(1);
        var clean = new AtomicBoolean();
        var accounts = mock(com.example.quant.account.AccountSnapshotService.class);
        engine.configureAccountSnapshot(accounts);
        try (var telemetry = new ExecutionTelemetry(pulse, new TradingProperties(TradingMode.DEMO, true, 60, false),
                mock(TimingStore.class)) {
            @Override public void queue(String name, int active, int size, int capacity) {
                super.queue(name, active, size, capacity);
                if ("single_confirmation".equals(name) && size > 0 && stopped.compareAndSet(false, true))
                    engine.shutdownDispatch();
            }
            @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner,
                                                          Long id, String symbol, boolean protection) {
                var scope = super.begin(event, owner, id, symbol, protection);
                return () -> {
                    scope.close();
                    ThreadLocal<?> span = (ThreadLocal<?>) org.springframework.test.util.ReflectionTestUtils
                            .getField(ExecutionSpan.class, "ACTIVE");
                    clean.set(span.get() == null && DecisionTrace.current() == null && AuthUserContext.currentUsername().isEmpty());
                    closed.countDown();
                };
            }
        }) {
            store.accept(tick(now));
            engine.configureDispatch(pulse,bindings);
            engine.tick();
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(stopped.get()).isTrue();
            assertThat(clean.get()).isTrue();
            var traces = telemetry.snapshot("alpha", null).traces();
            assertThat(traces).hasSize(1);
            assertThat(traces.get(0).status()).isEqualTo("REJECTED");
            assertThat(traces.get(0).reason()).isEqualTo("DISPATCH_STOPPED");
            assertThat(traces.get(0).timestamps().get("signalDetectedAt")).isEqualTo(now);
            verifyNoInteractions(accounts, gateway);
        }
    }

    @Test void continuousHoldingQuotesCannotStarveAnotherSymbolOrBypassPrivateRisk() throws Exception {
        agent.setActivePositionSide("long");
        var other = agent(2, "alpha", TradingAgentRunMode.AUTO);
        other.setActiveSymbol("SOL-USDT-SWAP");
        other.setSignalTtlSeconds(1);
        var ready = new CountDownLatch(2);
        var holding = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var seen = new LinkedBlockingQueue<String>();
        var priceRounds = new AtomicInteger();
        var valid = new AtomicBoolean();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        try (var scheduler = new SingleSymbolEventDispatch(pulse, bindings, w -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                if ("TIMER".equals(w.trigger().cause())) { ready.countDown(); return; }
                if (w.trigger().owner() != null) { seen.add(w.trigger().cause()); return; }
                if (w.route().id() == 1) {
                    int k = priceRounds.incrementAndGet();
                    if (k == 1) { holding.countDown(); await(proceed); }
                    if (k < 30 && done.getCount() != 0) {
                        BigDecimal px = BigDecimal.valueOf(k % 2 == 0 ? 94 : 106);
                        pulse.market(new MarketEvent.TickEvent(SYMBOL, px, px, px, BigDecimal.ONE, now, now));
                    }
                } else if (w.confirming()) {
                    w.confirm(other);
                } else {
                    seen.add("EVALUATE_" + priceRounds.get());
                    w.propose("test", current -> {
                        seen.add("CONFIRM_" + priceRounds.get());
                        valid.set(w.current(now));
                        done.countDown();
                        return null;
                    });
                }
            } finally { active.decrementAndGet(); }
        })) {
            scheduler.refresh(List.of(agent, other), now);
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            pulse.market(tick(now));
            assertThat(holding.await(2, TimeUnit.SECONDS)).isTrue();
            pulse.market(new MarketEvent.TickEvent(other.getActiveSymbol(), PRICE, PRICE, PRICE, PRICE, now, now));
            pulse.account("alpha", SYMBOL, "ORDER", now, now);
            pulse.account("alpha", SYMBOL, "FILL", now, now);
            pulse.account("alpha", SYMBOL, "MAKER", now, now);
            proceed.countDown();
            assertThat(done.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(peak.get()).isEqualTo(1);
            assertThat(valid.get()).isTrue();
            var order = List.copyOf(seen);
            assertThat(order.subList(0,3)).containsExactlyInAnyOrder("ORDER","FILL","MAKER");
            assertThat(order.get(3)).isIn("EVALUATE_1", "EVALUATE_2");
            assertThat(order.get(4)).isIn("CONFIRM_2", "CONFIRM_3");
        } finally { proceed.countDown(); }
    }

    @Test void ordinaryQuotesCannotRepeatAnExpiredMakerCancelButAnEarlyPrivateReportCanResolveIt() throws Exception {
        var json = new ObjectMapper();
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.PAUSED);
        long book = System.currentTimeMillis() - 12_000;
        var intent = new SingleSymbolLiveEntry.Intent("SScancel", SYMBOL, "long", 5, BigDecimal.ONE, PRICE,
                BigDecimal.valueOf(102), BigDecimal.valueOf(98), null, "rule", null,
                new ExitPolicyResolver().resolve(agent, SYMBOL).toJson(), "DEMO", book, book, PRICE);
        agent.setPendingEntryJson(json.writeValueAsString(intent));
        var terminal = new AtomicBoolean();
        when(gateway.queryOrder(any())).thenAnswer(i -> json.valueToTree(Map.of("code", "0", "data", List.of(
                Map.of("ordId", "123", "clOrdId", "SScancel", "instId", SYMBOL,
                        "state", terminal.get() ? "canceled" : "live", "accFillSz", "0")))));
        when(gateway.cancelOrder(any())).thenReturn(json.createObjectNode().put("code","0"));
        engine.configureDispatch(pulse,bindings);
        engine.tick();
        assertThat(completed()).isEqualTo("TIMER-protect");
        assertThat(agent.getPendingEntryJson()).isNotNull();
        for (int i = 0; i < 6; i++) {
            pulse.market(tick(now));
            assertThat(completed()).isEqualTo("TICK-protect");
        }
        verify(gateway, times(2)).queryOrder(any());
        verify(gateway, times(1)).cancelOrder(any());
        pulse.account("alpha", SYMBOL, "ORDER", now, now);
        assertThat(completed()).isEqualTo("ORDER-protect");
        verify(gateway, times(3)).queryOrder(any());
        verify(gateway,times(1)).cancelOrder(any());
        terminal.set(true);
        pulse.account("alpha", SYMBOL, "FILL", now, now);
        assertThat(completed()).isEqualTo("FILL-protect");
        verify(gateway,times(4)).queryOrder(any());
        verify(gateway,times(1)).cancelOrder(any());
        assertThat(agent.getPendingEntryJson()).isNull();
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        verifyNoInteractions(program);
    }

    @ParameterizedTest
    @ValueSource(strings = {"expired", "source", "monotonic"})
    void telemetryUsesRealEffectiveDeadlineAndSeparatesExpiredEventsFromEvaluatedSignals(String mode) throws Exception {
        agent.setSignalTtlSeconds(90);
        try (var telemetry = new ExecutionTelemetry(pulse, new TradingProperties(TradingMode.DEMO, true, 60, false),
                mock(TimingStore.class)) {
            @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner,
                                                          Long id, String symbol, boolean protection) {
                var scope = super.begin(event, owner, id, symbol, protection);
                return () -> { scope.close(); finished.add(event.cause() + "-entry"); };
            }
        }) {
            register();
            store.accept(tick(now));
            var source = "source".equals(mode) ? now.minusSeconds(4) : now;
            long age = "expired".equals(mode) ? 6 : "monotonic".equals(mode) ? 3 : 0;
            pulse.market(new MarketEvent.TickEvent(SYMBOL, PRICE, PRICE, PRICE, BigDecimal.ONE, source, now),
                    System.nanoTime() - TimeUnit.SECONDS.toNanos(age));
            assertThat(completed()).isEqualTo("TICK-entry");
            var snapshot = telemetry.snapshot("alpha", null);
            assertThat(snapshot.traces()).hasSize(1);
            var trace = snapshot.traces().get(0);
            if ("expired".equals(mode)) {
                assertThat(trace.reason()).isEqualTo("EVENT_EXPIRED");
                assertThat(trace.source()).isEqualTo("SIMULATED");
                assertThat(trace.timestamps()).doesNotContainKeys("signalDetectedAt", "signalEvaluatedAt");
                assertThat(snapshot.counters().get("single_event_expired")).isEqualTo(1L);
                assertThat(snapshot.counters().get("missed")).isZero();
                verifyNoInteractions(program);
            } else {
                assertThat(trace.timestamps().get("signalDetectedAt")).isEqualTo(now);
                var end = trace.timestamps().get("signalExpiresAt");
                if ("source".equals(mode)) assertThat(end).isEqualTo(now.plusSeconds(1));
                else assertThat(end).isAfter(now.plusSeconds(1)).isBeforeOrEqualTo(now.plusSeconds(2));
            }
        }
    }
}

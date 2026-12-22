package com.example.quant.agent.platform;

import com.example.quant.account.*;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.journal.*;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.*;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.news.*;
import com.example.quant.okxtrade.*;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.system.TradingReadinessService;
import com.example.quant.system.TradingEngineState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Offline fixture shared by the frozen timer and event builds. Never connects to the exchange. */
final class SingleSymbolBenchmarkFixture {
    static final DecisionJournal JOURNAL = benchmarkJournal(TradingMode.DEMO);

    static DecisionJournal benchmarkJournal(TradingMode mode) {
        // Keep the migration and all unique constraints. H2's MySQL compatibility mode can reissue an
        // AUTO_INCREMENT id under concurrent inserts. Use normal H2 for the benchmark's new in-memory DB.
        var db = new DriverManagerDataSource("jdbc:h2:mem:bench_journal_" + UUID.randomUUID()
                + ";IGNORECASE=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var migration = new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(migration).execute(db);
        return new DecisionJournal(new org.springframework.jdbc.core.JdbcTemplate(db),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db),
                new ObjectMapper().findAndRegisterModules(), new TradingProperties(mode, true, 60, false));
    }
    static final DriverManagerDataSource LOCKS = new DriverManagerDataSource(
            "jdbc:h2:mem:benchmark_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    static final String[] COINS = {"ETH", "SOL", "XRP", "ADA", "DOGE", "AVAX", "LINK", "DOT", "LTC", "UNI"};

    interface Events extends AutoCloseable {
        void publish(MarketEvent event, long receivedNanos);
        Map<String, Double> stages(Account account);
        @Override void close();
    }

    static void shutdown() throws InterruptedException {
        var receipts = (ThreadPoolExecutor) ReflectionTestUtils.getField(JOURNAL, "receipts");
        ReflectionTestUtils.invokeMethod(JOURNAL, "shutdown");
        assertThat(receipts.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }
    static final Instant T = Instant.parse("2026-11-19T12:00:10Z");
    static final String ETH = "ETH-USDT-SWAP";
    static final BigDecimal P = new BigDecimal("100");
    static final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    static BigDecimal n(String n) { return new BigDecimal(n); }
    // Distinct owners use distinct account-lock stripes. The contention case uses one owner and multiple symbols.
    static String owner(long id) {
        String prefix = "testp0-";
        return prefix + (char) (65 + id / 25) + (char) (65 + id % 25);
    }
    static JsonNode rows(List<?> data) {return json.valueToTree(Map.of("code","0","data",data));}
    static JsonNode row(Object data) {return rows(List.of(data));}
    static void set(Object o,String field,Object value){ReflectionTestUtils.setField(o,field,value);}
    static class Account {
        final TradingAgentEntity a = new TradingAgentEntity();
        volatile SingleSymbolTradeRecordEntity trade;
        final List<SingleSymbolProtectionLeg> legs = new CopyOnWriteArrayList<>();
        final Map<String,ObjectNode> regular = new ConcurrentHashMap<>(), algos = new ConcurrentHashMap<>();
        volatile ObjectNode entry;
        final String symbol;
        TradingMode venue = TradingMode.DEMO;
        volatile String signal = "", error = "", risk = "";
        volatile long start, done, eval, decided, allowed, guard, approved, protectedAt, protectedDone, slowRead;
        volatile long featureTime, firstRead, readDone, ack, fillRead, riskDone, detectedAt;
        volatile long detectedMs = -1;
        volatile long postMs = -1, evalMs = -1, scheduledMs = -1;
        volatile int checked, protectedCount, plans, posts, reads;
        volatile boolean validDecision;
        final long[] protectionWait = new long[5];
        final long[] protectionWork = new long[5];

        Account(long id, String owner, String symbol) {
            this.symbol = symbol;
            a.setId(id); a.setUserName(owner); a.setActiveSymbol(symbol);
            a.setNextTradeAt(T.minusSeconds(1));
            a.setRunMode(TradingAgentRunMode.AUTO); a.setMode(TradingAgentMode.SINGLE_SYMBOL);
            a.setStatus(TradingAgentStatus.RUNNING); a.setMaxLeverage(5); a.setAllocatedBudgetUsdt(n("1000"));
            a.setMaxDailyLossPct(n("3")); a.setSignalTtlSeconds(5);
            a.setDirectionPreference(id%2==0 ? TradingAgentDirection.SHORT_ONLY : TradingAgentDirection.LONG_ONLY);
            new ExitPolicyResolver().setOverrides(a,symbol,Map.of("rPct","1.5"));
        }
        List<PositionSummary> positions(){
            if (entry==null) return List.of();
            String size = ("sell".equals(entry.path("side").asText())?"-":"")+entry.path("accFillSz").asText();
            var price = n(entry.path("avgPx").asText());
            var notional = n(size).abs().multiply(price);
            return List.of(new PositionSummary(symbol, "net", size, price, BigDecimal.ZERO, null, null, "isolated",
                    n("5"), null, notional, null, venue == TradingMode.DEMO ? "OKX_DEMO" : "OKX_REAL", "MANAGED", "", P, P));
        }
        String semantics(){
            return String.join("|",String.valueOf(a.getId()),signal,String.valueOf(a.getLastDecision()),
                String.valueOf(a.getStatus()),String.valueOf(a.getActivePositionSide()),
                String.valueOf(a.getActiveEntryPrice()),String.valueOf(a.getActiveContractSize()),
                String.valueOf(a.getActiveMarginUsdt()),entry==null?"-":entry.path("ordType").asText(),
                trade==null?"-":trade.getLeverage()+"/"+trade.getSlPrice()+"/"+trade.getTpPrice()+"/"+
                trade.getTp2Price()+"/"+trade.getTp3Price()+"/"+trade.getConfirmedStopPrice()+"/"+
                trade.getConfirmedStopSize()+"/"+trade.getProtectionStatus()+"/"+trade.getFeeUsdt(),
                legs.stream().map(l->l.role+":"+l.requestedPrice+":"+l.requestedSize).sorted().toList().toString());
        }
    }
    static class Scenario implements AutoCloseable {
        final Map<Long,Account> all = new LinkedHashMap<>();
        final Map<String, Account> active = new ConcurrentHashMap<>();
        final Map<String, List<Account>> owners = new LinkedHashMap<>();
        final Set<String> symbols = new LinkedHashSet<>();
        final AtomicInteger maxActive = new AtomicInteger();
        final AtomicReference<String> failure = new AtomicReference<>();
        final int delayMs;
        final long durationMs;
        final OkxRestOrderGateway gateway;
        final Events events;
        volatile CountDownLatch completions;
        volatile boolean registration;
        volatile boolean protectionRound;
        volatile long baseMillis, started;
        volatile boolean expired, referenceOnly, holdsOnly;
        final TradingAgentRepository agents = mock(TradingAgentRepository.class);
        final AgentRunRepository runs = mock(AgentRunRepository.class);
        final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
        final SingleSymbolProtectionLegRepository legs = mock(SingleSymbolProtectionLegRepository.class);
        final OkxRestClient rest = mock(OkxRestClient.class);
        final PositionSnapshotService positions = mock(PositionSnapshotService.class);
        final TradingProperties settings;
        final SingleSymbolProperties single = new SingleSymbolProperties();
        final DecisionJournal journal;
        final OkxInstrumentRulesProvider rules = this::instrumentRules;
        OkxInstrumentRules instrumentRules(String symbol) {
            return new OkxInstrumentRules(symbol, BigDecimal.ONE, symbol.split("-")[0],
                    n(".01"), n(".01"), n(".01"), 100);
        }
        final InMemoryMarketStateStore store = new InMemoryMarketStateStore(this::now) {
            @Override public SymbolMarketView decisionSnapshot(String symbol, Instant at) {
                long begin = System.nanoTime();
                var view = super.decisionSnapshot(symbol, at);
                long elapsed = System.nanoTime() - begin;
                if (!registration && !protectionRound) {
                    var c = current();
                    if (c.eval == 0) c.featureTime += elapsed;
                    // Record actual observation of the executable event. Worker start alone is insufficient.
                    if (c.detectedAt == 0 && view != null && book(symbol, T, true).equals(view.latestBook())) {
                        c.detectedAt = System.nanoTime();
                        c.detectedMs = offset();
                    }
                }
                return view;
            }
        };
        final SingleSymbolRealtimeTradingEngine engine;
        Instant now() { return T.plusMillis(offset()); }

        // Only the phase relative to the old 2 s timer is virtual. Once dispatched the clock advances at wall speed.
        long offset() {
            return baseMillis + (referenceOnly || started == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }

        boolean outsideWindow() { return expired || durationMs > 0 && offset() >= durationMs; }

        void enter(long id) {
            var c = all.get(id);
            if (active.putIfAbsent(c.a.getUserName(), c) != null) failure.set("concurrent same-owner task");
            // A suspended observation holds neither a worker nor a connection. V2 measures active workers in queue().
            if (events == null) maxActive.accumulateAndGet(active.size(), Math::max);
            if (!registration && !protectionRound) {
                c.start = System.nanoTime();
                c.scheduledMs = offset();
            }
        }

        void leave(long id) {
            var c = all.get(id);
            if (!registration && !protectionRound) c.done = System.nanoTime();
            if (!active.remove(c.a.getUserName(), c)) failure.set("wrong owner on completion");
            completions.countDown();
        }

        OkxPositionMode positionMode() { return OkxPositionMode.NET; }

        JsonNode checkedPost(String path, Map<String,Object> payload, Runnable check) {
            check.run();
            return post(path,payload);
        }

        List<PositionSummary> open() {
            return owners.get(current().a.getUserName()).stream().flatMap(c -> c.positions().stream()).toList();
        }

        AccountDayRisk.Snapshot ledgerSnapshot(String owner) {
            var reserved = new HashMap<String, BigDecimal>();
            var holdings = new HashMap<AccountDayRisk.Position, BigDecimal>();
            for (var account : owners.get(owner)) {
                if (account.entry == null) continue;
                var order = account.entry;
                var price = n(order.path("avgPx").asText());
                var stop = n(order.path("attachAlgoOrds").get(0).path("slTriggerPx").asText());
                var qty = n(order.path("accFillSz").asText());
                var policy = new ExitPolicyResolver().describeForAccount(account.a, account.symbol).policy();
                reserved.put(account.symbol, SingleSymbolEntryRisk.lossPerContract(price, stop, policy, rules.rules(account.symbol)).multiply(qty));
                holdings.put(new AccountDayRisk.Position(account.symbol, order.path("side").asText()), qty);
            }
            return new AccountDayRisk.Snapshot(BigDecimal.ZERO, reserved, List.of(), holdings);
        }
        Account current() {
            if(!AuthUserContext.requiresBoundOkxAccount()) throw new AssertionError("missing bound account");
            return Objects.requireNonNull(active.get(AuthUserContext.currentUsername().orElseThrow()));
        }
        Scenario(int count, String topology, int delayMs, long durationMs, boolean eventDriven) throws Exception {
            this(count,topology,delayMs,durationMs,eventDriven,TradingMode.DEMO,JOURNAL,LOCKS);
        }

        Scenario(int count,String topology,int delayMs,long durationMs,boolean eventDriven,TradingMode mode,
                 DecisionJournal journal,DriverManagerDataSource locks) throws Exception {
            this.journal = journal;
            this.settings = new TradingProperties(mode,true,60,false);
            this.delayMs = delayMs;
            this.durationMs = durationMs;
            single.setEnabled(true);
            single.setAllowedTradingMode(mode);
            for (int i = 1; i <= count; i++) {
                String symbol = "SINGLE".equals(topology) ? ETH : COINS[(i - 1) % COINS.length] + "-USDT-SWAP";
                String owner = owner("SHARED".equals(topology) ? 1 : i);
                var c = new Account(i, owner, symbol);
                c.venue = mode;
                all.put((long) i, c);
                symbols.add(symbol);
                owners.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(c);
            }
            assertThat(owners.keySet().stream().map(o -> Math.floorMod(o.hashCode(), 64)).distinct().count())
                    .as("distinct lock stripes").isEqualTo(owners.size());
            when(agents.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL))
                .thenAnswer(i -> all.values().stream().filter(c -> !holdsOnly || c.posts == 1).map(c -> c.a).toList());
            when(agents.findById(anyLong())).thenAnswer(i->Optional.of(all.get(i.getArgument(0)).a));
            when(agents.findByUserNameOrderByUpdatedAtDesc(anyString())).thenAnswer(i->owners.get(i.getArgument(0)).stream().map(c -> c.a).toList());
            when(agents.flushRevision(any())).thenAnswer(i->i.<TradingAgentEntity>getArgument(0).getRevision()+1L);
            when(agents.fixedExecutionRevision(anyLong(),anyString())).thenAnswer(i->{
                var a=all.get(i.getArgument(0)).a;
                return a.getStatus()==TradingAgentStatus.RUNNING && a.getPendingEntryJson()!=null && a.getUserName().equals(i.getArgument(1))?
                    Optional.of(a.getRevision()):Optional.empty();
            });
            when(runs.save(any())).thenAnswer(i -> i.getArgument(0));
            when(trades.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(anyLong(),eq("OPEN")))
                .thenAnswer(i->Optional.ofNullable(all.get(i.getArgument(0)).trade));
            when(trades.save(any())).thenAnswer(i->{
                var t=i.<SingleSymbolTradeRecordEntity>getArgument(0); t.setId(t.getAgentId()); all.get(t.getAgentId()).trade=t; return t;});
            when(legs.findByTradeIdOrderByGenerationAsc(anyLong())).thenAnswer(i->List.copyOf(all.get(i.getArgument(0)).legs));
            when(legs.saveAndFlush(any())).thenAnswer(i->{
                var l=i.<SingleSymbolProtectionLeg>getArgument(0);var list=all.get(l.tradeId).legs;
                if(!list.contains(l))list.add(l);return l;});
            when(positions.verifiedPositions()).thenAnswer(i->open());
            when(positions.positions()).thenAnswer(i->open());
            when(positions.verifiedRiskPositions()).thenAnswer(i->open());
            when(rest.tradingMode()).thenReturn(mode);
            when(rest.privateGet(anyString())).thenAnswer(i->get(i.getArgument(0)));
            when(rest.publicGet(anyString())).thenAnswer(i->get(i.getArgument(0)));
            when(rest.privatePost(anyString(),any(Object.class),any(Runnable.class))).thenAnswer(i ->
                    checkedPost(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
            when(rest.privatePost(anyString(),anyMap())).thenAnswer(i->post(i.getArgument(0),i.getArgument(1)));
            when(rest.privatePost(anyString(),any(Object.class))).thenAnswer(i->post(i.getArgument(0),i.getArgument(1)));
            gateway = new OkxRestOrderGateway(rest, settings) {
                @Override public void prepareEntry(String id, String symbol, String direction, Long agent, Map<String, ?> facts) {
                    try { super.prepareEntry(id, symbol, direction, agent, facts); }
                    catch (RuntimeException cause) {
                        var root = cause;
                        while (root.getCause() instanceof RuntimeException next) root = next;
                        failure.set("prepare " + root.getClass().getSimpleName() + " " + root.getMessage());
                        throw cause;
                    }
                }
            };
            var accounts = new AccountSnapshotService(rest);
            set(accounts,"trading",settings);
            var ledger=mock(LedgerPnlService.class);
            when(ledger.summary(anyString())).thenReturn(new LedgerPnlService.Summary(null,null,null,null,BigDecimal.ZERO,"EXCHANGE_RECENT_LEDGER"));
            var daily=mock(AccountDayRisk.class);
            when(daily.read(anyString(),eq(mode.name()),any(),nullable(String.class))).thenAnswer(i -> ledgerSnapshot(i.getArgument(0)));
            var guard=new AccountRiskGuardService(new AccountRiskProperties(),null,null);
            var limits=new ContractProperties(true,"fixture",30,"SWAP","USDT",null,null,null,null,10,"isolated",null,n(".01"),n(".03"),null,false);
            var cfg = new AgentProperties();
            cfg.preConfirmRefresh().setMaxPriceDeviationPct(n("0.50"));
            var risk=new PreTradeRiskEngine(guard,accounts,positions,ledger,daily,mock(PendingOrderRepository.class),
                    agents,trades,rules,single,limits,cfg,json) {
                @Override public Approval verify(Map<String,Object> payload,TradingMode mode) {
                    var c=current(); c.guard=System.nanoTime();c.checked++;
                    try {
                        var approval = super.verify(payload, mode);
                        c.approved = System.nanoTime();
                        return approval;
                    } catch (RuntimeException failure) {
                        c.risk = failure.getMessage();
                        throw failure;
                    } finally {
                        c.riskDone = System.nanoTime();
                    }
                }
            };
            set(risk, "bills", mock(com.example.quant.ledger.AccountBillLedgerService.class));
            var ready=new TradingReadinessService();
            ready.update(TradingEngineState.READY,"READY");
            set(gateway,"entryRisk",risk);set(gateway,"tradingReadinessService",ready);set(gateway,"journal",journal);
            set(gateway,"exposureReductionGuard",new ExposureReductionGuard(positions,settings));
            var market=mock(OkxMarketService.class);
            var candles=new DirectionCandles(market);
            var news=mock(NewsDirectionGuard.class); var neutral = new NewsGateResult("NEUTRAL",10,"fixture",false);
            when(news.compare(anyString(),any(),anyDouble(),anyDouble())).thenReturn(new NewsDirectionGuard.Comparison(neutral,neutral,null));
            var scorer=new DirectionalConfluenceScorer(new DirectionalStructureAnalyzer(candles),
                new DirectionalFlowAndAnchorAnalyzer(candles,store),news,trades,false,true);
            scorer.configureTradingMode(settings);
            var audit=new DirectionSignalAuditService(mock(DirectionSignalAuditRepository.class),market,true);
            var program=new SingleSymbolProgramDecision(scorer,audit,true,false,false,true) {
                @Override Decision evaluate(TradingAgentEntity a,String s,BigDecimal px,InMemoryMarketStateStore.SymbolMarketView v,
                        BigDecimal atr, DirectionCandles candles, Instant at) {
                    var c=current();c.eval=System.nanoTime();c.evalMs=offset(); c.plans++;
                    var d=super.evaluate(a,s,px,v,atr,candles,at);
                    c.decided = System.nanoTime();
                    c.validDecision = d.direction() != null && d.skip() == null;
                    var f=DecisionTrace.current().signal();
                    c.signal=d.direction()+"/"+d.skip()+"/"+f.get("longScore")+"/"+f.get("shortScore")+"/"+f.get("regime")+"/"+d.maker()+"/"+d.riskMultiplier();
                    return d;
                }
            };
            var protection=new SingleSymbolProtectionService(trades,legs,positions,rules,gateway,settings) {
                @Override public void reconcile(TradingAgentEntity a,String s){
                    var c = current();
                    int i = c.protectedCount++;
                    long at = System.nanoTime();
                    if (i == 0) c.protectedAt = at;
                    super.reconcile(a, s);
                    long done = System.nanoTime();
                    if (i == 0) c.protectedDone = done;
                    c.protectionWait[i] = at - started;
                    c.protectionWork[i] = done - at;
                }
            };
            var lock = new SingleSymbolAccountLock(locks);
            engine=new SingleSymbolRealtimeTradingEngine(agents,runs,store,gateway,rules,this::positionMode,
                    positions,rest,single,guard,json,new ExitPolicyResolver()) {
                @Override AgentRunEntity processAgent(Long id,boolean force){
                    enter(id);
                    try { return super.processAgent(id, force); }
                    catch(RuntimeException ex) { all.get(id).error = ex.toString(); throw ex; }
                    finally { leave(id); }
                }
            };
            var yellow=new SingleSymbolYellowLight(scorer,rules,true);
            engine.yellowLight=yellow;set(protection,"yellowLight",yellow);
            engine.configureAccountSnapshot(accounts);engine.configureEntryLimit(limits,cfg);
            engine.configureLedger(trades);engine.configureProgram(program);engine.configureSystemExit(legs,settings);
            engine.configureProtection(protection,lock,null);
            set(engine,"directionCandles",candles);set(engine,"journal",journal);
            for (String symbol : symbols) {
                for (int i = 60; i >= 1; i--) {
                    var open = T.minusSeconds(10 + i * 60L);
                    var close = open.plusSeconds(60);
                    store.accept(new MarketEvent.CandleEvent(symbol, "1m", open, P, n("100.1"), n("99.9"),
                            P, BigDecimal.TEN, true, close, close));
                }
                var prior = T.minusMillis(1);
                store.accept(new MarketEvent.TickEvent(symbol, P, P, P, BigDecimal.ONE, prior, prior));
                store.accept(book(symbol, prior, false));
            }
            // V1 builds compile this fixture and the main class alone, without V2 production or test classes.
            String bridge = Scenario.class.getPackageName() + ".SingleSymbolBenchmarkEvents";
            if (Arrays.stream(TradingAgentRepository.class.getMethods())
                    .anyMatch(method -> "fixedApprovalRevision".equals(method.getName()))) {
                Class.forName(bridge).getDeclaredMethod("bindApproval", Scenario.class).invoke(null, this);
            }
            events = eventDriven ? (Events) Class.forName(bridge)
                    .getDeclaredConstructor(Scenario.class).newInstance(this) : null;
        }

        static MarketEvent.BookEvent book(String symbol, Instant at, boolean open) {
            // The original signal price is 100. Outside the window a fresh, two-sided book deviates by 2%.
            return new MarketEvent.BookEvent(symbol, List.of(new MarketEvent.BookLevel(n(open ? "99.99" : "101.99"), P)),
                    List.of(new MarketEvent.BookLevel(n(open ? "100.01" : "102.01"), P)), at.toEpochMilli(), at, at);
        }

        void run(boolean timer, long virtualWaitMs, boolean beginning) throws InterruptedException {
            baseMillis = virtualWaitMs;
            var targets = all.values().stream().filter(c -> !holdsOnly || c.posts == 1).toList();
            var books = holdsOnly ? targets.stream().map(c -> c.symbol).distinct().toList() : List.copyOf(symbols);
            completions = new CountDownLatch(targets.size());
            started = System.nanoTime();
            for (String symbol : books) {
                if (registration) break;
                var at = T.plusMillis(beginning && !protectionRound ? 0 : virtualWaitMs);
                var book = book(symbol, at, beginning && !expired);
                if (!store.accept(book)) throw new AssertionError("book rejected " + symbol + " " + at);
                if (beginning && !protectionRound && durationMs > 0 && baseMillis >= durationMs
                        && !store.accept(book(symbol, T.plusMillis(durationMs), false)))
                    throw new AssertionError("closing book rejected");
                if (!timer) events.publish(book, started);
            }
            if (timer) engine.tick();
            if (!completions.await(20, TimeUnit.SECONDS))
                throw new AssertionError("unfinished agents " + completions.getCount() + " " + failure);
            assertThat(failure.get()).isNull();
            for (var c : all.values()) assertThat(c.error).isEmpty();
        }

        void prepare() throws InterruptedException {
            registration = true;
            run(true, -2000, false);
            registration = false;
            assertThat(all.values()).allMatch(a -> a.posts == 0 && a.eval == 0);
            maxActive.set(0);
        }

        long execute(long phase) throws InterruptedException {
            run(events == null, events == null ? phase : 0, true);
            return started;
        }

        void endWindow() throws InterruptedException {
            protectionRound = true;
            expired = true;
            // V1 never polls solely because this final event arrived.
            if (events != null) run(false, durationMs, false);
            else if (baseMillis < durationMs) {
                for (String symbol : symbols) store.accept(book(symbol, T.plusMillis(durationMs), false));
                baseMillis = Math.max(durationMs, offset());
                started = System.nanoTime();
            }
        }

        void reconcile() throws InterruptedException {
            protectionRound = true;
            holdsOnly = true;
            var held = all.values().stream().filter(c -> c.posts == 1).toList();
            assertThat(held).isNotEmpty();
            // For a filled window trial V2 already received the closing book as the first extra pulse.
            int completed = held.get(0).protectedCount;
            assertThat(completed).isEqualTo(events != null && durationMs > 0 ? 2 : 1);
            for (int i = completed; i <= 4; i++) {
                long next = offset() + 100;
                Instant tradeAt = T.plusMillis(next - 1);
                for (String symbol : symbols)
                    store.accept(new MarketEvent.TickEvent(symbol, P, P, P, BigDecimal.ONE, tradeAt, tradeAt));
                run(events == null, next, true);
            }
            for (var c : all.values()) {
                if (c.posts == 0) {
                    assertThat(c.protectedCount).isZero();
                    assertThat(c.trade).isNull();
                    assertThat(c.legs).isEmpty();
                    continue;
                }
                assertThat(c.posts).isEqualTo(1);
                assertThat(c.protectedCount).isEqualTo(5);
                assertThat(c.trade.getProtectionStatus()).isIn("PROTECTION_CONFIRMED", "SINGLE_TARGET_PROTECTED");
            }
        }

        @Override public void close() {
            if (events != null) events.close();
        }

        JsonNode get(String path){
            var c=current();
            if(path.contains("/account/balance")){
                if (c.reads == 0) c.firstRead = System.nanoTime();
                if (c.reads++ == 0 && c.a.getId() == 1 && delayMs > 0) {
                    long at = System.nanoTime();
                    try { Thread.sleep(delayMs); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    c.slowRead = System.nanoTime() - at;
                }
                var result = row(Map.of("totalEq", "1000", "details", List.of(Map.of("ccy", "USDT", "availBal", "1000"))));
                if (c.reads == 1) c.readDone = System.nanoTime();
                return result;
            }
            if(path.contains("account/max-size"))return row(Map.of("instId",c.symbol,"maxBuy","20","maxSell","20"));
            if(path.contains("account/positions") || path.contains("trade/orders-pending"))return rows(List.of());
            if (path.contains("market/books")) {
                boolean outside = outsideWindow();
                return row(Map.of("asks", List.of(List.of(outside ? "102.01" : "100.01", "100")),
                        "bids", List.of(List.of(outside ? "101.99" : "99.99", "100")), "ts", System.currentTimeMillis()));
            }
            if(path.contains("position-tiers"))return row(Map.of("instFamily",c.symbol.replace("-SWAP",""),"minSz","0","maxSz","50","mmr","0.003","maxLever","100"));
            if(path.contains("mark-price"))return row(Map.of("instId",c.symbol,"markPx","100","ts",System.currentTimeMillis()));
            if(path.contains("market/ticker"))return rows(List.of());
            if(path.contains("trade/orders-algo-pending"))return rows(path.contains("ordType=oco")?List.of():List.copyOf(c.algos.values()));
            if(path.contains("trade/order?")){
                String ref = path.substring(path.lastIndexOf("=") + 1);
                var record = Objects.requireNonNull(c.regular.get(ref), ref);
                var response = row(record);
                if (record == c.entry && c.fillRead == 0) c.fillRead = System.nanoTime();
                return response;
            }
            throw new AssertionError(path);
        }
        JsonNode post(String path, Map<String,Object> payload) {
            var c=current();
            if(path.contains("account/set-leverage"))return row(payload);
            ObjectNode item=json.valueToTree(payload);
            if(path.endsWith("order-algo")){
                String cid=item.path("algoClOrdId").asText();
                item.put("algoId",cid+"algo").put("state","live");
                c.algos.put(cid,item);
                return row(Map.of("algoId",cid+"algo","algoClOrdId",cid,"sCode","0"));
            }
            if(!path.endsWith("trade/order")) throw new AssertionError(path);
            String id=item.path("clOrdId").asText();
            String oid="SS".equals(id.substring(0,2))?Long.toString(100000+c.a.getId()):id+"ord";
            c.regular.put(id,item);c.regular.put(oid,item);
            item.put("ordId",oid).put("posSide","net");
            if ("true".equals(item.path("reduceOnly").asText())) item.put("accFillSz","0").put("state","live");
            else {
                c.allowed=System.nanoTime(); c.posts++; c.postMs=offset();
                var price=item.path("px").asText("100");
                item.put("state","filled").put("accFillSz",item.path("sz").asText()).put("avgPx",price)
                    .put("fee","-0.05").put("feeCcy","USDT");
                c.entry=item;
                var stop=item.path("attachAlgoOrds").get(0);
                String key=stop.path("attachAlgoClOrdId").asText();
                var attached=json.createObjectNode().put("instId",c.symbol).put("algoClOrdId",key).put("algoId",key+"id")
                    .put("state","live").put("posSide","net").put("side",item.path("side").asText().equals("buy")?"sell":"buy")
                    .put("slTriggerPxType","mark").put("slOrdPx","-1").put("slTriggerPx",stop.path("slTriggerPx").asText())
                    .put("sz",item.path("sz").asText());
                c.algos.put(key,attached);
            }
            var ack = row(Map.of("instId", c.symbol, "ordId", oid, "sCode", "0", "clOrdId", id));
            if (item == c.entry) c.ack = System.nanoTime();
            return ack;
        }
    }
}

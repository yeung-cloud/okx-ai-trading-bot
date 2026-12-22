package com.example.quant.agent.platform;

import com.example.quant.account.*;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.*;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.latency.*;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.news.*;
import com.example.quant.okxtrade.*;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.system.TradingEngineState;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import static org.mockito.Mockito.*;

/** Closed-world DEMO fixture. No Spring application, HTTP client, environment configuration or real credentials. */
final class ExecutionSoakScenario implements AutoCloseable {
    static final String ETH = "ETH-USDT-SWAP";
    static final BigDecimal PRICE = new BigDecimal("100");
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    static final TradingProperties DEMO = new TradingProperties(TradingMode.DEMO, true, 60, false);
    static BigDecimal n(String n) { return new BigDecimal(n); }
    static JsonNode rows(List<?> data) { return JSON.valueToTree(Map.of("code", "0", "data", data)); }
    static JsonNode row(Object item) { return rows(List.of(item)); }
    static String owner(long id) { return "isolated-soak-" + id; }
    // A Mockito invocation log would grow with the lifetime of the probe.
    static <T> T stub(Class<T> type) { return mock(type, withSettings().stubOnly()); }
    static void set(Object instance, String name, Object value) {
        ReflectionTestUtils.setField(instance, name, value);
    }

    final ExecutionPulse pulse = new ExecutionPulse();
    final InMemoryMarketStateStore store = new InMemoryMarketStateStore(Instant::now);
    final OkxMarketService market = stub(OkxMarketService.class);
    final ExecutionSoakMetrics metrics;
    final ExecutionSoakFeed feed;
    final JdbcTemplate db;
    final DecisionJournal journal;
    final SingleSymbolRealtimeTradingEngine engine;
    final SingleSymbolAccountLock lock;
    final ExecutionSoakRisk riskProbe = new ExecutionSoakRisk();
    final Map<Long, Wallet> wallets = new LinkedHashMap<>();
    final Map<String, Wallet> owners = new HashMap<>();
    private final OkxRestClient rest = stub(OkxRestClient.class);
    private final TradingAgentRepository agents = stub(TradingAgentRepository.class);
    private final SingleSymbolTradeRecordRepository trades = stub(SingleSymbolTradeRecordRepository.class);
    private final SingleSymbolProtectionLegRepository legs = stub(SingleSymbolProtectionLegRepository.class);
    private final PositionSnapshotService positions = stub(PositionSnapshotService.class);
    private final AtomicLong ids = new AtomicLong(100);
    private final Set<String> submitted = ConcurrentHashMap.newKeySet();

    static final class Wallet {
        final TradingAgentEntity agent = new TradingAgentEntity();
        final List<SingleSymbolProtectionLeg> legs = new CopyOnWriteArrayList<>();
        final Map<String,ObjectNode> orders = new ConcurrentHashMap<>(), algos = new ConcurrentHashMap<>();
        volatile ObjectNode position;
        volatile SingleSymbolTradeRecordEntity trade;
        volatile long fillNanos;
        volatile String approved;
        long makerDeadline;
        int attempts;
        Wallet(long id) {
            agent.setId(id);
            agent.setUserName(owner(id));
            agent.setActiveSymbol(ETH);
            agent.setRunMode(TradingAgentRunMode.AUTO);
            agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
            agent.setStatus(TradingAgentStatus.RUNNING);
            agent.setMaxLeverage(5);
            agent.setAllocatedBudgetUsdt(n("1000"));
            agent.setMaxDailyLossPct(n("3"));
            agent.setSignalTtlSeconds(5);
            agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
            new ExitPolicyResolver().setOverrides(agent, ETH, Map.of("rPct", "1.5"));
        }
        List<PositionSummary> positions() {
            if (position == null) return List.of();
            return List.of(new PositionSummary(ETH, "net", position.path("accFillSz").asText(), PRICE,
                    null, null, null, "isolated", null, null, null, null, "OKX_DEMO", "MANAGED", "", PRICE, null));
        }
    }

    private Wallet current() {
        var wallet = owners.get(AuthUserContext.currentUsername().orElse(""));
        metrics.require(wallet != null && AuthUserContext.requiresBoundOkxAccount()
                && wallet.agent.getUserName().equals(metrics.owner()), "wrong_owner");
        return wallet;
    }

    ExecutionSoakScenario(HikariDataSource pool) {
        var tx = new DataSourceTransactionManager(pool);
        db = new JdbcTemplate(pool);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql"),
                new ClassPathResource("db/migration/V95__execution_timing.sql")).execute(pool);
        metrics = new ExecutionSoakMetrics(pulse, new TimingStore(db, JSON, DEMO));
        journal = new DecisionJournal(db, tx, JSON, DEMO);
        feed = new ExecutionSoakFeed(pulse, store, market, metrics);
        for (long id = 1; id <= 5; id++) {
            var w = new Wallet(id);
            wallets.put(id, w);
            owners.put(owner(id), w);
        }
        repositories();
        exchange();
        var rules = (OkxInstrumentRulesProvider) s ->
                new OkxInstrumentRules(ETH, BigDecimal.ONE,"ETH",n(".01"),n(".01"),n(".01"),100);
        var settings = new SingleSymbolProperties();
        settings.setEnabled(true);
        settings.setAllowedTradingMode(TradingMode.DEMO);
        var limits = new ContractProperties(true,"fixture",30,"SWAP","USDT",null,null,null,null,
                10,"isolated",null,n(".01"),n(".03"),null,false);
        var cfg = new AgentProperties();
        cfg.preConfirmRefresh().setMaxPriceDeviationPct(n("0.50"));
        var accounts = new AccountSnapshotService(rest);
        set(accounts, "trading", DEMO);
        var daily = stub(AccountDayRisk.class);
        when(daily.read(anyString(),eq("DEMO"),any(),nullable(String.class))).thenAnswer(i ->
                new AccountDayRisk.Snapshot(owner(3).equals(i.getArgument(0)) ? n("-100") : BigDecimal.ZERO, Map.of()));
        var guard = new AccountRiskGuardService(new AccountRiskProperties(), null, null);
        var risk = new PreTradeRiskEngine(guard, accounts, positions, riskProbe.ledger, daily,
                stub(PendingOrderRepository.class), agents, trades, rules, settings, limits, cfg, JSON) {
            @Override public Approval verify(Map<String,Object> payload, TradingMode mode) {
                long start = System.nanoTime();
                var wallet = current();
                metrics.increment("risk_calls");
                try {
                    var approval = super.verify(payload, mode);
                    metrics.require(mode == TradingMode.DEMO, "wrong_venue");
                    metrics.require(wallet.agent.getId() != 3, "loss_limit_bypassed");
                    wallet.approved = payload.get("clOrdId").toString();
                    return approval;
                } catch (RuntimeException failure) {
                    if (wallet.agent.getId() == 3 && failure.getMessage() != null
                            && failure.getMessage().contains("DAILY_LOSS")) metrics.increment("loss_veto");
                    else metrics.increment("unexpected_risk_failure");
                    throw failure;
                } finally { metrics.since("risk_with_mock_reads", start); }
            }
        };
        var gateway = new OkxRestOrderGateway(rest, DEMO) {
            @Override public void prepareEntry(String id, String symbol, String side, Long agent, Map<String,?> facts) {
                long start = System.nanoTime();
                super.prepareEntry(id, symbol, side, agent, facts);
                metrics.since("journal_prepare", start);
            }
        };
        var ready = new TradingReadinessService();
        ready.update(TradingEngineState.READY, "READY");
        set(gateway, "pulse", pulse);
        set(gateway, "entryRisk", risk);
        set(gateway, "tradingReadinessService", ready);
        set(gateway, "journal", journal);
        set(gateway, "exposureReductionGuard", new ExposureReductionGuard(positions, DEMO));
        var candles = new DirectionCandles(market);
        var news = stub(NewsDirectionGuard.class);
        var neutral = new NewsGateResult("NEUTRAL",10,"fixture",false);
        when(news.compare(anyString(),any(),anyDouble(),anyDouble()))
                .thenReturn(new NewsDirectionGuard.Comparison(neutral,neutral,null));
        var scorer = new DirectionalConfluenceScorer(new DirectionalStructureAnalyzer(candles),
                new DirectionalFlowAndAnchorAnalyzer(candles,store), news, trades, false, true);
        scorer.configureTradingMode(DEMO);
        var audit = new DirectionSignalAuditService(stub(DirectionSignalAuditRepository.class), market, true);
        var program = new SingleSymbolProgramDecision(scorer, audit, true, false, false, true) {
            @Override Decision evaluate(TradingAgentEntity a, String s, BigDecimal px,
                    InMemoryMarketStateStore.SymbolMarketView view, BigDecimal atr, DirectionCandles bars, Instant at) {
                long start = System.nanoTime();
                metrics.require(metrics.freshTrigger(), "stale_evaluation");
                metrics.phaseFromTrigger("evaluation");
                try { return super.evaluate(a, s, px, view, atr, bars, at); }
                finally { metrics.since("direction", start); }
            }
        };
        var protection = new SingleSymbolProtectionService(trades, legs, positions, rules, gateway, DEMO) {
            @Override public void reconcile(TradingAgentEntity a, String s) {
                var wallet = current();
                super.reconcile(a, s);
                metrics.increment("protection_checks");
                if (!pulse.trusted(ETH)) metrics.increment("protection_during_outage");
                metrics.phaseFromTrigger("protection");
                if (wallet.fillNanos > 0 && protectedPosition()) {
                    metrics.since("first_protection", wallet.fillNanos);
                    wallet.fillNanos = 0;
                }
            }
        };
        lock = new SingleSymbolAccountLock(pool) {
            @Override public <T> T run(String owner, Supplier<T> work) {
                long start = System.nanoTime();
                boolean dispatch = Thread.currentThread().getName().startsWith("single_");
                if (dispatch) metrics.enter(owner);
                try { return runMeasured(owner, work, start); }
                finally { if (dispatch) metrics.leave(owner); }
            }
            private <T> T runMeasured(String owner, Supplier<T> work, long start) {
                var acquired = new AtomicBoolean();
                T result = super.run(owner, () -> {
                    acquired.set(true);
                    metrics.since("lock_acquire", start);
                    long held = System.nanoTime();
                    try { return work.get(); }
                    finally { metrics.since("lock_held", held); }
                });
                if (!acquired.get()) metrics.increment("lock_busy");
                return result;
            }
        };
        var runs = stub(AgentRunRepository.class);
        when(runs.save(any())).thenAnswer(i -> i.getArgument(0));
        engine = new SingleSymbolRealtimeTradingEngine(agents, runs, store, gateway, rules, () -> OkxPositionMode.NET,
                positions, rest, settings, guard, JSON, new ExitPolicyResolver());
        var yellow = new SingleSymbolYellowLight(scorer, rules, true);
        engine.yellowLight = yellow;
        set(protection, "yellowLight", yellow);
        engine.configureAccountSnapshot(accounts);
        engine.configureEntryLimit(limits,cfg);
        engine.configureLedger(trades);
        engine.configureProgram(program);
        engine.configureSystemExit(legs,DEMO);
        engine.configureProtection(protection,lock,new TransactionTemplate(tx));
        set(gateway,"accountLock",lock);
        set(engine,"directionCandles",candles);
        set(engine,"journal",journal);
        var bindings = stub(JpaOkxCredentialRepository.class);
        when(bindings.activeBindingIds(anyString())).thenAnswer(i -> List.of(owners.get(i.getArgument(0)).agent.getId()));
        engine.configureDispatch(pulse,bindings);
    }

    private void repositories() {
        when(agents.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL))
                .thenAnswer(i -> wallets.values().stream().map(w -> w.agent).toList());
        when(agents.findById(anyLong())).thenAnswer(i -> Optional.of(wallets.get(i.getArgument(0)).agent));
        when(agents.findByUserNameOrderByUpdatedAtDesc(anyString()))
                .thenAnswer(i -> List.of(owners.get(i.getArgument(0)).agent));
        when(agents.flushRevision(any())).thenAnswer(i -> i.<TradingAgentEntity>getArgument(0).getRevision()+1);
        when(agents.fixedApprovalRevision(anyLong(),anyString(),anyString())).thenAnswer(i -> {
            var a = wallets.get(i.getArgument(0)).agent;
            return a.getStatus() == TradingAgentStatus.RUNNING && a.getPendingEntryJson() == null
                    && a.getUserName().equals(i.getArgument(1)) && a.getActiveSymbol().equals(i.getArgument(2))
                    ? java.util.Optional.of(a.getRevision()) : java.util.Optional.empty();
        });
        when(agents.fixedExecutionRevision(anyLong(),anyString())).thenAnswer(i -> {
            var a = wallets.get(i.getArgument(0)).agent;
            return a.getStatus() == TradingAgentStatus.RUNNING && a.getPendingEntryJson() != null
                    && a.getUserName().equals(i.getArgument(1)) ? Optional.of(a.getRevision()) : Optional.empty();
        });
        when(trades.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(anyLong(),eq("OPEN")))
                .thenAnswer(i -> Optional.ofNullable(wallets.get(i.getArgument(0)).trade));
        when(trades.save(any())).thenAnswer(i -> {
            var t = i.<SingleSymbolTradeRecordEntity>getArgument(0);
            t.setId(t.getAgentId());
            wallets.get(t.getAgentId()).trade = t;
            return t;
        });
        when(legs.findByTradeIdOrderByGenerationAsc(anyLong()))
                .thenAnswer(i -> List.copyOf(wallets.get(i.getArgument(0)).legs));
        when(legs.saveAndFlush(any())).thenAnswer(i -> {
            var leg = i.<SingleSymbolProtectionLeg>getArgument(0);
            var list = wallets.get(leg.tradeId).legs;
            if (!list.contains(leg)) list.add(leg);
            return leg;
        });
        when(positions.verifiedPositions()).thenAnswer(i -> current().positions());
        when(positions.positions()).thenAnswer(i -> current().positions());
        when(positions.verifiedRiskPositions()).thenAnswer(i -> current().positions());
    }

    boolean protectedPosition() {
        var w = wallets.get(1L);
        var t = w.trade;
        return t != null && t.getProtectionStatus() != null
                && t.getConfirmedStopPrice() != null && t.getConfirmedStopPrice().signum() > 0
                && t.getConfirmedStopSize() != null && t.getConfirmedStopSize().compareTo(w.agent.getActiveContractSize()) == 0
                && Set.of("PROTECTION_CONFIRMED","SINGLE_TARGET_PROTECTED").contains(t.getProtectionStatus());
    }

    private void exchange() {
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        when(rest.privateGet(anyString())).thenAnswer(i -> get(i.getArgument(0)));
        when(rest.publicGet(anyString())).thenAnswer(i -> get(i.getArgument(0)));
        when(rest.privatePost(anyString(),any(Object.class),any(Runnable.class))).thenAnswer(
                i -> post(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(rest.privatePost(anyString(),anyMap())).thenAnswer(i -> post(i.getArgument(0),i.getArgument(1), null));
        when(rest.privatePost(anyString(),any(Object.class))).thenAnswer(i -> post(i.getArgument(0),i.getArgument(1), null));
    }

    private JsonNode get(String path) {
        // Parallel algorithm queries carry the strict owner, but no submitting-thread measurement context.
        if (path.contains("trade/orders-algo-pending")) {
            var w = owners.get(AuthUserContext.currentUsername().orElse(""));
            metrics.require(w != null && AuthUserContext.requiresBoundOkxAccount()
                    && w.agent.getUserName().equals(metrics.owner()), "algo_owner");
            return rows(path.contains("ordType=oco") ? List.of() : List.copyOf(w.algos.values()));
        }
        var w = current();
        if (path.contains("/account/balance"))
            return row(Map.of("totalEq","1000","details",List.of(Map.of("ccy","USDT","availBal","1000"))));
        if (path.contains("account/max-size")) return row(Map.of("instId",ETH,"maxBuy","20","maxSell","20"));
        if (path.contains("account/positions") || path.contains("trade/orders-pending")) return rows(List.of());
        if (path.contains("market/books")) {
            boolean drift = w.agent.getId() == 5;
            if (drift) metrics.increment("drift_injected");
            return row(Map.of("asks",List.of(List.of(drift ? "102.01":"100.01","100")),
                    "bids",List.of(List.of(drift ? "101.99":"99.99","100")), "ts", System.currentTimeMillis()));
        }
        if (path.contains("position-tiers")) return row(Map.of("instFamily","ETH-USDT","minSz","0",
                "maxSz","50","mmr","0.003","maxLever","100"));
        if (path.contains("mark-price")) return row(Map.of("instId",ETH,"markPx","100","ts",System.currentTimeMillis()));
        if (path.contains("market/ticker")) return rows(List.of());
        if (path.contains("trade/order?")) {
            var found = w.orders.get(path.substring(path.lastIndexOf('=') + 1));
            metrics.require(found != null, "unmatched_order");
            return row(found);
        }
        metrics.require(false, "unexpected_get");
        return null;
    }

    private JsonNode post(String path, Object payload, Runnable check) throws Exception {
        var w = current();
        metrics.require(com.example.quant.latency.ParallelApiWindow.parentOwner() == null, "parallel_write");
        ObjectNode item = JSON.valueToTree(payload);
        boolean entry = path.endsWith("trade/order") && !item.path("reduceOnly").asBoolean(false);
        long id = w.agent.getId();
        if (entry && id == 2 && ++w.attempts % 2 == 0) {
            pulse.account(owner(2), ETH, "BALANCE", null, Instant.now());
            try {
                check.run();
            } catch (OrderNotSubmittedException changed) {
                metrics.require("ENTRY_ACCOUNT_CHANGED".equals(changed.getMessage()), "wrong_veto");
                metrics.increment("account_change_veto");
                throw changed;
            }
            metrics.require(false, "account_change_bypass");
        }
        if (check != null) check.run();
        if (path.contains("account/set-leverage")) return row(payload);
        if (path.endsWith("order-algo")) {
            String cid = item.path("algoClOrdId").asText();
            item.put("algoId",cid+"algo").put("state","live");
            metrics.require(!cid.isBlank() && w.algos.putIfAbsent(cid,item) == null,"duplicate_algo");
            return row(Map.of("algoId",cid+"algo","algoClOrdId",cid,"sCode","0"));
        }
        String client = item.path("clOrdId").asText();
        if (path.endsWith("cancel-order")) {
            var existing = w.orders.get(client);
            metrics.require(id == 4 && existing != null && "live".equals(existing.path("state").asText()), "wrong_cancel");
            long lag = System.currentTimeMillis() - w.makerDeadline;
            metrics.require(w.makerDeadline != 0 && lag >= 0,"premature_cancel");
            metrics.record("maker_cancel_lag",TimeUnit.MILLISECONDS.toNanos(lag));
            existing.put("state","canceled");
            metrics.increment("maker_cancel");
            return row(Map.of("sCode","0","clOrdId",client,"ordId",existing.path("ordId").asText()));
        }
        metrics.require(path.endsWith("trade/order"), "unexpected_post");
        metrics.require(!client.isBlank() && submitted.add(client), "duplicate_order");
        var oid = Long.toString(ids.incrementAndGet());
        item.put("ordId",oid).put("posSide","net");
        if (!entry) {
            item.put("accFillSz","0").put("state","live");
            w.orders.put(client,item);
            w.orders.put(oid,item);
        } else {
            metrics.require(check != null && client.equals(w.approved), "risk_bypass");
            w.approved = null;
            var intent = JSON.readValue(w.agent.getPendingEntryJson(), SingleSymbolLiveEntry.Intent.class);
            metrics.require(client.equals(intent.id()) && ETH.equals(intent.symbol())
                    && "DEMO".equals(intent.exchangeMode()) && intent.size().compareTo(n(item.path("sz").asText())) == 0,
                    "wrong_intent");
            metrics.require(id != 3 && id != 5, "veto_bypass");
            metrics.require(pulse.trusted(ETH) && metrics.freshTrigger(), "stale_submit");
            metrics.require(db.queryForObject("SELECT COUNT(*) FROM quant_decision_event"
                    + " WHERE owner_name=? AND venue='DEMO' AND stage='AUTHORIZED' AND submission_id=?",
                    Integer.class, owner(id), client) == 1, "journal_missing");
            metrics.phaseFromTrigger("submit_mock_venue");
            ExecutionSpan.submitted();
            metrics.increment("entry_posts");
            if (id == 2) {
                metrics.increment("explicit_reject");
                throw new OkxApiRejectedException("SOAK_REJECTED");
            }
            if (id == 4) {
                metrics.require("post_only".equals(item.path("ordType").asText()), "not_maker");
                w.makerDeadline = intent.bookTime() + 10_000;
                metrics.require(w.orders.values().stream().noneMatch(o -> "live".equals(o.path("state").asText())),
                        "duplicate_maker");
                w.orders.clear();
                item.put("state","live").put("accFillSz","0");
                metrics.increment("maker_open");
            } else {
                metrics.require(w.position == null, "duplicate_entry");
                item.put("state","filled").put("accFillSz",item.path("sz").asText())
                        .put("avgPx",item.path("px").asText("100")).put("fee","-0.05").put("feeCcy","USDT");
                w.fillNanos = System.nanoTime();
                w.position = item;
                var stop = item.path("attachAlgoOrds").get(0);
                String key = stop.path("attachAlgoClOrdId").asText();
                w.algos.put(key, JSON.createObjectNode().put("instId",ETH).put("algoClOrdId",key)
                        .put("algoId",key+"id").put("state","live").put("posSide","net").put("side","sell")
                        .put("slTriggerPxType","mark").put("slOrdPx","-1").put("slTriggerPx",stop.path("slTriggerPx").asText())
                        .put("sz",item.path("sz").asText()));
            }
            w.orders.put(client,item);
            w.orders.put(oid,item);
            if (id == 1) {
                metrics.increment("lost_ack_filled");
                throw new IllegalStateException("SOAK_LOST_ACK");
            }
        }
        return row(Map.of("instId",ETH,"ordId",oid,"sCode","0","clOrdId",client));
    }

    @Override public void close() {
        engine.shutdownDispatch();
        feed.close();
        metrics.close();
        ReflectionTestUtils.invokeMethod(journal, "shutdown");
    }
}

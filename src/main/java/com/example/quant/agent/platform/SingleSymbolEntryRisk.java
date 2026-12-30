package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionSpan;
import com.example.quant.latency.ParallelApiWindow;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.pit.PointInTimeClock;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.example.quant.agent.platform.SingleSymbolLiveEntry.EntryRiskException;

/** Pre-trade facts for a new USDT-linear isolated position. All risk fractions use entry notional. */
final class SingleSymbolEntryRisk {
    private static final BigDecimal ONE = BigDecimal.ONE;

    private static final BigDecimal MARGIN_BUFFER_FACTOR = new BigDecimal("0.90");

    record Plan(BigDecimal entry, BigDecimal stop, BigDecimal firstTarget, BigDecimal maxContracts,
                boolean longSide, ExitPolicy policy, BigDecimal suggestedPct) {}

    // LiveEntry requotes and replans synchronously on each retry. Bind only this agent's
    // new order, without resizing a pending intent.
    private static final ThreadLocal<EntrySizing> ACTIVE_ENTRY = new ThreadLocal<>();

    static final class EntrySizing implements AutoCloseable {
        private final TradingAgentEntity agent;
        private final double multiplier;
        private final BigDecimal equity;
        private final EntrySizing previous;

        private EntrySizing(TradingAgentEntity agent, double multiplier, BigDecimal equity) {
            this.equity = equity;
            this.agent = agent;
            this.multiplier = multiplier;
            this.previous = ACTIVE_ENTRY.get();
        }

        @Override public void close() {
            if (previous == null) ACTIVE_ENTRY.remove();
            else ACTIVE_ENTRY.set(previous);
        }
    }

    static EntrySizing forEntry(TradingAgentEntity agent, double multiplier, BigDecimal equity) {
        var sizing = new EntrySizing(agent, multiplier, equity);
        ACTIVE_ENTRY.set(sizing);
        return sizing;
    }

    static BigDecimal exchangeEquity(TradingAgentEntity agent, SingleSymbolTradeRecordRepository trades,
                                     com.example.quant.config.TradingMode mode) {
        return ledgerEquity(agent, trades, FixedSymbolExchangeScope.capture(mode));
    }

    static BigDecimal venueEquity(TradingAgentEntity agent, SingleSymbolTradeRecordRepository trades,
                                  com.example.quant.config.TradingMode mode) {
        return agent.getRunMode() == TradingAgentRunMode.PAPER
                ? ledgerEquity(agent, trades, "PAPER") : exchangeEquity(agent, trades, mode);
    }

    private static BigDecimal ledgerEquity(TradingAgentEntity agent, SingleSymbolTradeRecordRepository trades,
                                            String venue) {
        if (trades == null) throw new IllegalStateException("ENTRY_LEDGER_UNKNOWN: 无法确认当前交易环境的结算账本");
        BigDecimal base = agent.getAllocatedBudgetUsdt();
        if (base == null) return BigDecimal.ZERO;
        var pnl = trades.settledAgentNet(agent.getUserName(), agent.getId(), venue);
        return base.add(pnl == null ? BigDecimal.ZERO : pnl);
    }

    private static BigDecimal sizingEquity(TradingAgentEntity agent) {
        var sizing = ACTIVE_ENTRY.get();
        return sizing != null && sizing.agent == agent ? sizing.equity : agent.currentEquityUsdt();
    }

    static BigDecimal lossRate(com.example.quant.config.ContractProperties contracts,
                               com.example.quant.config.AgentProperties agents) {
        BigDecimal percent = agents.risk().singleTradeRiskPercent();
        BigDecimal rate = contracts.maxSingleLossRate();
        return rate == null || percent == null ? BigDecimal.ZERO : rate.min(percent.movePointLeft(2));
    }

    static BigDecimal lossLimitedSize(TradingAgentEntity agent, BigDecimal equity, BigDecimal rate,
                                      Plan plan, OkxInstrumentRules rules) {
        var sizing = ACTIVE_ENTRY.get();
        double multiplier = sizing != null && sizing.agent == agent ? sizing.multiplier : 1.0;
        if (equity == null || equity.signum() <= 0 || rate == null || rate.signum() <= 0
                || rate.compareTo(ONE) > 0 || !Double.isFinite(multiplier) || multiplier <= 0) {
            throw new EntryRiskException("ENTRY_LOSS_BUDGET_UNKNOWN: 单笔风险预算不可用");
        }
        BigDecimal budget = equity.min(sizingEquity(agent)).multiply(rate)
                .multiply(BigDecimal.valueOf(Math.min(1.0, multiplier)));
        BigDecimal perContract = lossPerContract(plan.entry(), plan.stop(), plan.policy(), rules);
        BigDecimal cap = rules.floorToLot(budget.divide(perContract, 24, RoundingMode.DOWN));
        if (cap.compareTo(rules.minSize()) < 0)
            throw new EntryRiskException("ENTRY_LOSS_MIN_SIZE: 最小下单量的预计止损和往返成本超过单笔风险预算");
        return cap;
    }

    static BigDecimal lossPerContract(BigDecimal entry, BigDecimal stop, ExitPolicy policy, OkxInstrumentRules rules) {
        return entry.subtract(stop).abs().add(entry.multiply(policy.costFraction())).multiply(rules.contractValue());
    }

    static Plan plan(TradingAgentEntity agent, String symbol, String side, BigDecimal entry,
                     OkxInstrumentRules rules, ExitPolicy policy, BigDecimal reference, BigDecimal suggestedStop, int leverage) {
        var sizing = ACTIVE_ENTRY.get();
        double multiplier = sizing != null && sizing.agent == agent ? sizing.multiplier : 1.0;
        return plan(agent, symbol, side, entry, rules, policy, reference, suggestedStop, leverage, multiplier);
    }

    static Plan plan(TradingAgentEntity agent, String symbol, String side, BigDecimal entry,
                     OkxInstrumentRules rules, ExitPolicy policy, BigDecimal reference, BigDecimal suggestedStop,
                     int leverage, double riskMultiplier) {
        if (entry == null || entry.signum() <= 0 || rules.tickSize().signum() <= 0
                || !symbol.equals(rules.instId()) || !symbol.equals(rules.contractValueCurrency() + "-USDT-SWAP")
                || !("long".equals(side) || "short".equals(side))) {
            throw new EntryRiskException("ENTRY_INSTRUMENT_UNKNOWN: 无法确认线性 USDT 合约、方向或报价精度");
        }
        boolean longSide = "long".equals(side);
        BigDecimal costMove = entry.multiply(policy.costFraction());
        // Carry the suggested percentage from the analysis quote onto the fresh executable quote.
        // Compute tick counts against the original denominator to avoid an extra tick at an exact boundary.
        BigDecimal suggestedPct = policy.rPct();
        BigDecimal quote = BigDecimal.valueOf(100);
        BigDecimal proposedStop = longSide ? quote.subtract(suggestedPct) : quote.add(suggestedPct);
        if (suggestedStop != null) {
            if (reference == null || reference.signum() <= 0 || suggestedStop.signum() <= 0
                    || (longSide ? suggestedStop.compareTo(reference) >= 0 : suggestedStop.compareTo(reference) <= 0)) {
                throw new EntryRiskException("ENTRY_STOP_DIRECTION: 建议止损不在入场价的亏损方向");
            }
            quote = reference;
            proposedStop = suggestedStop;
            suggestedPct = reference.subtract(suggestedStop).abs().movePointRight(2)
                    .divide(reference, java.math.MathContext.DECIMAL128);
        }
        BigDecimal tickSize = rules.tickSize();
        BigDecimal proposedTicks = entry.multiply(proposedStop).divide(quote.multiply(tickSize), 0,
                longSide ? RoundingMode.FLOOR : RoundingMode.CEILING);
        BigDecimal floorDistance = entry.multiply(policy.minimumRiskFraction());
        BigDecimal boundary = longSide ? entry.subtract(floorDistance) : entry.add(floorDistance);
        BigDecimal floorStop = tick(boundary, tickSize, !longSide);
        BigDecimal candidate = proposedTicks.multiply(tickSize);
        BigDecimal stop = longSide ? candidate.min(floorStop) : candidate.max(floorStop);
        BigDecimal distance = entry.subtract(stop).abs();
        if (stop.signum() <= 0 || distance.signum() <= 0 || distance.compareTo(entry) >= 0) {
            throw new EntryRiskException("ENTRY_STOP_GRID: 成本和价格步长下没有有效的初始止损");
        }
        BigDecimal effectivePct = distance.movePointRight(2).divide(entry, java.math.MathContext.DECIMAL128);
        policy = ExitPolicyResolver.calibrate(agent, policy.withRiskPct(effectivePct), leverage);
        BigDecimal targetMove = distance.multiply(policy.tp1R());
        BigDecimal tp;
        try {
            tp = ExitLadder.targets(entry, distance, longSide, policy, rules).tp1();
        } catch (IllegalArgumentException invalidTargets) {
            throw new EntryRiskException("ENTRY_TARGET_GRID: " + invalidTargets.getMessage());
        }
        if (targetMove.compareTo(costMove) <= 0 || tp.subtract(entry).abs().compareTo(costMove) <= 0) {
            throw new EntryRiskException("ENTRY_TP1_COST: 第一档止盈扣除往返成本后没有正收益");
        }
        BigDecimal equity = sizingEquity(agent);
        if (equity.signum() <= 0 || leverage <= 0 || !Double.isFinite(riskMultiplier)) {
            throw new EntryRiskException("ENTRY_SIZING_INVALID: Agent 净值、杠杆或风险倍率无效");
        }
        BigDecimal multiplier = BigDecimal.valueOf(Math.max(0.1, Math.min(1.0, riskMultiplier)));
        BigDecimal maxNotional = equity.multiply(BigDecimal.valueOf(leverage)).multiply(MARGIN_BUFFER_FACTOR)
                .multiply(multiplier);
        BigDecimal contractNotional = entry.multiply(rules.contractValue());
        BigDecimal maxContracts = rules.floorToLot(maxNotional.divide(contractNotional, 24, RoundingMode.DOWN));
        if (maxContracts.compareTo(rules.minSize()) < 0) {
            throw new EntryRiskException("ENTRY_RISK_MIN_SIZE: 可用保证金与风险倍率折算后不足最小张数");
        }
        return new Plan(entry, stop, tp, maxContracts, longSide, policy, suggestedPct);
    }

    private static BigDecimal tick(BigDecimal value, BigDecimal tick, boolean roundUp) {
        return value.divide(tick, 0, roundUp ? RoundingMode.CEILING : RoundingMode.FLOOR).multiply(tick);
    }

    static final class SignalChanged extends EntryRiskException {
        SignalChanged(String message) { super(message); }
    }

    enum MarketCheck { CURRENT, EXPIRED, UNTRUSTED, DRIFT }

    /** 新仓的方向信号有独立时效。重取可成交价格不能延长旧方向的寿命。 */
    record SignalWindow(Instant evaluatedAt, Instant priceAt, Instant bookAt, Instant minuteCloseAt,
                        int ttlSeconds, BigDecimal maxDeviationPct, PointInTimeClock clock, Supplier<MarketCheck> checkMarket,
                        BooleanSupplier accountCurrent, Supplier<MarketEvent.BookEvent> latestBook) {
        SignalWindow(Instant evaluatedAt, Instant priceAt, Instant bookAt, Instant minuteCloseAt,
                     int ttlSeconds, BigDecimal maxDeviationPct, PointInTimeClock clock, BooleanSupplier eventCurrent) {
            this(evaluatedAt, priceAt, bookAt, minuteCloseAt, ttlSeconds, maxDeviationPct, clock,
                    () -> eventCurrent.getAsBoolean() ? MarketCheck.CURRENT : MarketCheck.EXPIRED, () -> true, null);
        }

        SignalWindow(Instant evaluatedAt, Instant priceAt, Instant bookAt, Instant minuteCloseAt,
                     int ttlSeconds, BigDecimal maxDeviationPct, PointInTimeClock clock) {
            this(evaluatedAt, priceAt, bookAt, minuteCloseAt, ttlSeconds, maxDeviationPct, clock, () -> true);
        }

        // Keep one account version from the first sizing read through final submission. A report
        // or a disconnect between checking resting orders and setting leverage invalidates both.
        SignalWindow watchAccount(ExecutionPulse events, String owner) {
            long start = events.accountVersion(owner);
            return new SignalWindow(evaluatedAt, priceAt, bookAt, minuteCloseAt, ttlSeconds, maxDeviationPct,
                    clock, checkMarket, () -> events.accountVersion(owner) == start, latestBook);
        }

        SignalWindow watchBook(Supplier<MarketEvent.BookEvent> visible) {
            return new SignalWindow(evaluatedAt, priceAt, bookAt, minuteCloseAt, ttlSeconds, maxDeviationPct,
                    clock, checkMarket, accountCurrent, visible);
        }

        private void requireAccount(boolean orderCheck) {
            if (accountCurrent.getAsBoolean()) return;
            // Keep gateway rejections on the original order-error cooldown. Earlier read-only
            // checks have not submitted anything and discard only this superseded decision.
            if (orderCheck) throw new OrderNotSubmittedException("ENTRY_ACCOUNT_CHANGED", null);
            throw new SignalChanged("ENTRY_ACCOUNT_CHANGED: 账户状态已变化，等待重新评估");
        }

        MarketCheck validate(Instant now) {
            if (!InMemoryMarketStateStore.freshPrice(priceAt, now) || evaluatedAt.isAfter(now)
                    || now.isAfter(evaluatedAt.plusSeconds(Math.max(1, ttlSeconds)))
                    || bookAt != null && !freshBook(bookAt, now)
                    || minuteCloseAt != null && !freshMinute(minuteCloseAt, now)) return MarketCheck.EXPIRED;
            try {
                return java.util.Objects.requireNonNull(checkMarket.get());
            } catch (RuntimeException unavailable) {
                // An observation failure after intent persistence still means no order went out.
                return MarketCheck.EXPIRED;
            }
        }

        static boolean freshBook(Instant at, Instant now) {
            return at != null && !at.isAfter(now) && !at.isBefore(now.minusMillis(BOOK_MAX_AGE_MS));
        }

        static boolean freshMinute(Instant at, Instant now) {
            return at != null && !at.isAfter(now) && at.isAfter(now.minusSeconds(60));
        }

        // Stop a superseded account round at the next read boundary. Keep price and depth checks in place.
        void requireUnexpired() { remainingNanos(); }

        long remainingNanos() {
            requireAccount(false);
            Instant expires = evaluatedAt.plusSeconds(Math.max(1, ttlSeconds));
            Instant now = clock.now();
            if (now.isAfter(expires)) {
                throw new SignalChanged("ENTRY_SIGNAL_STALE: 方向信号已过期，停止后续查询并等待重新评估");
            }
            return java.time.Duration.between(now,expires).toNanos();
        }

        void requireCurrent(BigDecimal reference, BigDecimal executable) {
            requireAccount(false);
            requirePrice(reference, executable);
        }

        void requireSubmission(BigDecimal reference, BigDecimal executable) {
            requireAccount(true);
            requirePrice(reference, executable);
        }

        private void requirePrice(BigDecimal reference, BigDecimal executable) {
            MarketCheck observation;
            try {
                observation = validate(clock.now());
            } catch (RuntimeException unavailable) {
                observation = MarketCheck.EXPIRED;
            }
            if (observation == MarketCheck.DRIFT)
                throw new SignalChanged("ENTRY_SIGNAL_DRIFT: 最新交易价格偏离原方向信号，等待重新评估");
            if (observation == MarketCheck.UNTRUSTED)
                throw new SignalChanged("MARKET_UNTRUSTED: 行情连接或数据版本已变化，等待重新评估");
            if (observation != MarketCheck.CURRENT)
                throw new SignalChanged("ENTRY_SIGNAL_STALE: 方向信号或原行情过期，等待重新评估");
            if (maxDeviationPct != null && (reference == null || reference.signum() <= 0 || executable == null
                    || executable.subtract(reference).abs().compareTo(reference.multiply(maxDeviationPct).movePointLeft(2)) > 0)) {
                throw new SignalChanged("ENTRY_SIGNAL_DRIFT: 交易所报价偏离原方向信号，等待重新评估");
            }
        }
    }

    private static final long BOOK_MAX_AGE_MS = 10_000;

    record Book(BigDecimal entry, BigDecimal contracts, long timestamp, BigDecimal makerPrice,
                List<MarketEvent.BookLevel> prefix) {
        Book(BigDecimal entry, BigDecimal contracts, long timestamp) {
            this(entry, contracts, timestamp, entry, List.of());
        }
        void requireFresh() { requireFreshTimestamp(timestamp, "ENTRY_BOOK_STALE"); }
    }

    static Book book(OkxRestClient rest, String symbol, boolean longSide, BigDecimal slippagePct) {
        JsonNode rows = read("ENTRY_BOOK_UNKNOWN", () -> rest.publicGet(
                "/api/v5/market/books?instId=" + OkxRestClient.encode(symbol) + "&sz=50"));
        JsonNode row = rows.path(0);
        // The V5 books response is scoped by its request and need not echo instId.
        if (rows.size() != 1 || row.has("instId") && !symbol.equals(row.path("instId").asText())) {
            throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 委托簿与请求不匹配");
        }
        JsonNode side = row.path(longSide ? "asks" : "bids");
        BigDecimal best = null;
        BigDecimal depth = BigDecimal.ZERO;
        BigDecimal previous = null;
        var prefix = new ArrayList<MarketEvent.BookLevel>(5);
        for (JsonNode level : side) {
            BigDecimal price;
            BigDecimal quantity;
            try {
                price = new BigDecimal(level.path(0).asText(""));
                quantity = new BigDecimal(level.path(1).asText(""));
            } catch (NumberFormatException ex) {
                throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 报价或张数无效");
            }
            if (price.signum() <= 0 || quantity.signum() <= 0 || previous != null
                    && (longSide ? price.compareTo(previous) <= 0 : price.compareTo(previous) >= 0)) {
                throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 委托簿价格或顺序无效");
            }
            if (best == null) best = price;
            if (price.subtract(best).abs().compareTo(best.multiply(slippagePct.movePointLeft(2))) > 0) break;
            if (prefix.size() < 5) prefix.add(new MarketEvent.BookLevel(price,quantity));
            depth = depth.add(quantity);
            previous = price;
        }
        if (best == null) throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 当前方向没有可成交报价");
        BigDecimal makerPrice = best;
        JsonNode passiveSide = row.path(longSide ? "bids" : "asks");
        if (passiveSide.isArray() && !passiveSide.isEmpty()) {
            try {
                BigDecimal passiveBest = new BigDecimal(passiveSide.get(0).path(0).asText(""));
                if (passiveBest.signum() > 0) makerPrice = passiveBest;
            } catch (NumberFormatException ignored) {
                // fallback to best
            }
        }
        var book = new Book(best, depth, row.path("ts").asLong(0), makerPrice, List.copyOf(prefix));
        book.requireFresh();
        return book;
    }

    static void requireFreshTimestamp(long timestamp, String reason) {
        long now = System.currentTimeMillis();
        if (timestamp < now - BOOK_MAX_AGE_MS || timestamp > now + 2_000) {
            throw new EntryRiskException(reason + ": 价格时间戳缺失或已过期");
        }
    }

    record Mark(BigDecimal price, long timestamp) {
        void requireFresh() {
            requireFreshTimestamp(timestamp, "ENTRY_MARK_STALE");
        }
    }

    static Mark mark(OkxRestClient rest, String symbol) {
        JsonNode rows = read("ENTRY_MARK_UNKNOWN", () -> rest.publicGet(
                "/api/v5/public/mark-price?instType=SWAP&instId=" + OkxRestClient.encode(symbol)));
        JsonNode row = rows.path(0);
        if (rows.size() != 1 || !symbol.equals(row.path("instId").asText())) {
            throw new EntryRiskException("ENTRY_MARK_UNKNOWN: 无法确认合约标记价格");
        }
        Mark mark = new Mark(number(row, "markPx", "ENTRY_MARK_UNKNOWN"), row.path("ts").asLong(0));
        if (mark.price().signum() <= 0) throw new EntryRiskException("ENTRY_MARK_UNKNOWN: 标记价格无效");
        mark.requireFresh();
        return mark;
    }

    // Conditional/oco are the only types which OKX allows together in a single request.
    // Two batches (4 + 3) keep trigger ahead of chase while staying well under OKX's 20/2s limit.
    private static final List<String> ALGO_GROUPS = List.of(
            "conditional,oco", "trigger", "move_order_stop", "smart_iceberg", "chase", "iceberg", "twap");
    private static final int ALGO_BATCH = 4;
    // At most three auxiliary reads across the process. Saturation falls back to the submitting thread.
    private static final Executor ALGO_READS = new ThreadPoolExecutor(0, ALGO_BATCH - 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(null, task, "quant-entry-algo-read", 0, false);
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());

    static <A> A preflight(SignalWindow window, Supplier<A> read) {
        return window == null ? read.get() : com.example.quant.crypto.OkxEntryRead.within(window::remainingNanos,read);
    }

    record Reads<A, B>(A first, B second) {}

    // Read-only and joined before leaving the account lock. Never transfer a trading authorization.
    static <A, B> Reads<A, B> readPair(String phase, SignalWindow window, Supplier<A> first, Supplier<B> second) {
        long started = System.nanoTime();
        try (var calls = new ParallelApiWindow()) {
            if (window != null) window.requireUnexpired();
            if (!AuthUserContext.requiresBoundOkxAccount()) {
                A left = preflight(window,first);
                return new Reads<>(left,preflight(window,second));
            }
            String owner = AuthUserContext.currentUsername().orElseThrow();
            var right = CompletableFuture.supplyAsync(() -> calls.capture(
                    () -> AuthUserContext.withBoundOkxAccount(owner, () -> preflight(window,second))), ALGO_READS);
            // Even a caller-runs fallback or a failed first read must join the whole pair.
            var left = CompletableFuture.supplyAsync(() -> calls.capture(() -> preflight(window,first)), Runnable::run);
            try {
                CompletableFuture.allOf(left, right).join();
                return new Reads<>(left.join(), right.join());
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException ex) throw ex;
                if (failure.getCause() instanceof Error error) throw error;
                throw failure;
            }
        } finally {
            ExecutionSpan.stage(phase, System.nanoTime() - started);
        }
    }

    /** Fetch public evidence only after the complete flatness check. The requested tier table
     * depends on the instrument family, not on the still unknown order size. Select a tier only
     * after applying the actual price, cash, depth, lot and loss caps. Keep the book and sizing
     * errors ahead of any deferred tier/mark rejection, as on the sequential path. */
    record Quote(Book book, java.util.function.Function<BigDecimal, Reads<Tier, Mark>> prices) {}

    record FinalRiskReads<P, F>(P positions, long positionsNanos, F funds, RuntimeException fundsFailure, long fundsNanos) {}

    /** Overlap the two independent final exchange reads under the same account lock and join both before returning. */
    static <P, F> FinalRiskReads<P, F> readFinalPositionsAndFunds(String owner, Supplier<P> readPositions, Supplier<F> readFunds) {
        var deadline = com.example.quant.crypto.OkxEntryRead.capture();
        try (var calls = new ParallelApiWindow()) {
            var fundsFuture = CompletableFuture.supplyAsync(() -> calls.capture(() -> {
                long started = System.nanoTime();
                try {
                    F value = AuthUserContext.withBoundOkxAccount(owner,
                            () -> com.example.quant.crypto.OkxEntryRead.propagate(deadline, readFunds));
                    return new TimedObservation<>(value, null, System.nanoTime() - started);
                } catch (RuntimeException failure) {
                    return new TimedObservation<F>(null, failure, System.nanoTime() - started);
                }
            }), ALGO_READS);
            P open;
            long posNanos;
            TimedObservation<F> observed = null;
            long posStart = System.nanoTime();
            try {
                open = calls.capture(readPositions);
                posNanos = System.nanoTime() - posStart;
            } finally {
                // Never leave a bound exchange read running after leaving the account lock, even on failure.
                try {
                    observed = fundsFuture.join();
                } catch (CompletionException failed) {
                    if (failed.getCause() instanceof Error error) throw error;
                    throw failed;
                }
            }
            return new FinalRiskReads<>(open, posNanos, observed.value(), observed.failure(), observed.nanos());
        }
    }

    private record TimedObservation<T>(T value, RuntimeException failure, long nanos) {}

    private record Observation<T>(T value, RuntimeException failure) {
        T require() {
            if (failure != null) throw failure;
            return value;
        }
    }

    private static <T> CompletableFuture<Observation<T>> observe(ParallelApiWindow calls, String owner,
                                                               SignalWindow window, Supplier<T> task) {
        return CompletableFuture.supplyAsync(() -> calls.capture(() -> {
            try {
                return new Observation<>(AuthUserContext.withBoundOkxAccount(owner, () -> preflight(window,task)), null);
            } catch (RuntimeException failure) {
                return new Observation<>(null, failure);
            }
        }), ALGO_READS);
    }

    static Quote quote(OkxRestClient rest, String symbol, boolean longSide, BigDecimal slippagePct, SignalWindow window) {
        Supplier<Book> depth = () -> book(rest, symbol, longSide, slippagePct);
        if (!AuthUserContext.requiresBoundOkxAccount()) {
            return new Quote(preflight(window, depth), qty -> readPair("risk_prices", window,
                    () -> tier(rest,symbol,qty), () -> mark(rest,symbol)));
        }
        if (window != null) window.requireUnexpired();
        String owner = AuthUserContext.currentUsername().orElseThrow();
        long started = System.nanoTime();
        try (var calls = new ParallelApiWindow()) {
            var rows = observe(calls,owner,window,() -> tierRows(rest,symbol));
            var price = observe(calls,owner,window,() -> mark(rest,symbol));
            Book book;
            try {
                book = calls.capture(() -> preflight(window,depth));
            } finally {
                // Never release the account lease while a worker is still reading, even on failure.
                CompletableFuture.allOf(rows,price).join();
            }
            var tiers = rows.join();
            var mark = price.join();
            if (window != null) window.requireUnexpired();
            book.requireFresh();
            return new Quote(book, qty -> new Reads<>(selectTier(symbol,qty,tiers.require()), mark.require()));
        } finally {
            ExecutionSpan.stage("risk_quote", System.nanoTime() - started);
        }
    }

    static void requireFlat(OkxRestClient rest, String symbol, OkxPositionMode mode) {
        requireFlat(rest, symbol, mode, null);
    }

    static void requireFlat(OkxRestClient rest, String symbol, OkxPositionMode mode, SignalWindow window) {
        String id = OkxRestClient.encode(symbol);
        long began = System.nanoTime();
        try { requireAllAlgoGroups(rest, symbol, mode, window); }
        finally { ExecutionSpan.stage("risk_algo_wall", System.nanoTime() - began); }
        // A formerly pending trigger may have turned into an ordinary order/position during those reads.
        if (window != null) window.requireUnexpired();
        JsonNode positions = read("ENTRY_POSITION_UNKNOWN", () -> preflight(window,
                () -> rest.privateGet("/api/v5/account/positions?instId=" + id)));
        for (JsonNode row : positions) {
            if (!symbol.equals(row.path("instId").asText()) || number(row, "pos", "ENTRY_POSITION_UNKNOWN").signum() != 0) {
                throw new EntryRiskException("ENTRY_EXISTING_POSITION: 当前合约已有持仓或结果不匹配，无法估算独立新仓强平价");
            }
        }
        if (window != null) window.requireUnexpired();
        JsonNode open = read("ENTRY_ORDERS_UNKNOWN", () -> preflight(window,
                () -> rest.privateGet("/api/v5/trade/orders-pending?instId=" + id)));
        if (!open.isEmpty()) throw new EntryRiskException("ENTRY_OPEN_ORDERS: 合约尚有未完成委托，新增仓位风险不确定");
    }

    private static void requireAllAlgoGroups(OkxRestClient rest, String symbol, OkxPositionMode mode, SignalWindow window) {
        String owner = AuthUserContext.requiresBoundOkxAccount()
                ? AuthUserContext.currentUsername().orElseThrow() : null;
        for (int start = 0; start < ALGO_GROUPS.size(); start += ALGO_BATCH) {
            if (window != null) window.requireUnexpired();
            int end = Math.min(start + ALGO_BATCH, ALGO_GROUPS.size());
            List<String> batch = ALGO_GROUPS.subList(start, end);
            long began = System.nanoTime();
            try {
                if (owner == null) {
                    for (String types : batch) requireNoOpeningAlgos(rest, symbol, mode, types, window);
                } else {
                    checkBatch(rest, symbol, mode, owner, batch, window);
                }
            } finally {
                ExecutionSpan.stage("risk_algo_" + (start / ALGO_BATCH + 1), System.nanoTime() - began);
            }
            if (Thread.currentThread().isInterrupted())
                throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 条件委托查询中断");
        }
    }

    private static void checkBatch(OkxRestClient rest, String symbol, OkxPositionMode mode,
                                   String owner, List<String> typesInBatch, SignalWindow window) {
        var reads = new ArrayList<CompletableFuture<Void>>(ALGO_BATCH);
        try (var calls = new ParallelApiWindow()) {
            try {
                for (String types : typesInBatch) {
                    reads.add(CompletableFuture.runAsync(calls.wrap(() ->
                            AuthUserContext.withBoundOkxAccount(owner, () -> {
                                requireNoOpeningAlgos(rest, symbol, mode, types, window);
                                return null;
                            })), ALGO_READS));
                }
            } finally {
                // All in-flight pages must finish inside the account lock, including on rejection.
                try {
                    CompletableFuture.allOf(reads.toArray(CompletableFuture<?>[]::new)).join();
                } catch (CompletionException failed) {
                    if (failed.getCause() instanceof EntryRiskException risk) throw risk;
                    if (failed.getCause() instanceof Error error) throw error;
                    throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 条件委托查询失败", failed.getCause());
                }
            }
        }
    }

    private static void requireNoOpeningAlgos(OkxRestClient rest, String symbol, OkxPositionMode mode, String types,
                                              SignalWindow window) {
        String path = "/api/v5/trade/orders-algo-pending?instType=SWAP&instId=" + OkxRestClient.encode(symbol)
                + "&ordType=" + OkxRestClient.encode(types) + "&limit=100";
        Set<String> expectedTypes = Set.of(types.split(","));
        Set<String> cursors = new HashSet<>();
        String after = "";
        for (int page = 0; page < 10; page++) {
            if (window != null) window.requireUnexpired();
            String request = after.isEmpty() ? path : path + "&after=" + OkxRestClient.encode(after);
            JsonNode rows = read("ENTRY_ALGO_UNKNOWN", () -> preflight(window, () -> rest.privateGet(request)));
            for (JsonNode row : rows) {
                String type = row.path("ordType").asText("");
                String side = row.path("side").asText("");
                String posSide = row.path("posSide").asText("");
                if (!symbol.equals(row.path("instId").asText()) || !"SWAP".equals(row.path("instType").asText())
                        || !expectedTypes.contains(type) || !Set.of("buy", "sell").contains(side))
                    throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 条件委托身份或方向不确定");
                boolean closing = mode == OkxPositionMode.NET
                        ? "net".equals(posSide) && "true".equals(row.path("reduceOnly").asText())
                        : "long".equals(posSide) && "sell".equals(side) || "short".equals(posSide) && "buy".equals(side);
                if (!closing) throw new EntryRiskException("ENTRY_PENDING_ALGO: 当前合约尚有可能增加仓位的 " + type + " 委托");
            }
            if (rows.size() < 100) return;
            after = rows.path(rows.size() - 1).path("algoId").asText("");
            if (after.isBlank() || !cursors.add(after)) break;
        }
        throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 未能确认完整的条件委托分页");
    }

    record Tier(BigDecimal mmr, BigDecimal maxLeverage) {}

    private static JsonNode tierRows(OkxRestClient rest, String symbol) {
        String family = symbol.substring(0, symbol.length() - "-SWAP".length());
        return read("ENTRY_TIER_UNKNOWN", () -> rest.publicGet(
                "/api/v5/public/position-tiers?instType=SWAP&tdMode=isolated&instFamily=" + OkxRestClient.encode(family)));
    }

    static Tier tier(OkxRestClient rest, String symbol, BigDecimal quantity) {
        return selectTier(symbol,quantity,tierRows(rest,symbol));
    }

    private static Tier selectTier(String symbol, BigDecimal quantity, JsonNode rows) {
        String family = symbol.substring(0, symbol.length() - "-SWAP".length());
        Tier chosen = null;
        for (JsonNode row : rows) {
            if (!family.equals(row.path("instFamily").asText())) continue;
            BigDecimal min = number(row, "minSz", "ENTRY_TIER_UNKNOWN");
            BigDecimal max = number(row, "maxSz", "ENTRY_TIER_UNKNOWN");
            if (min.signum() < 0 || max.compareTo(min) <= 0) throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 档位边界无效");
            if (quantity.compareTo(min) < 0 || quantity.compareTo(max) > 0) continue;
            BigDecimal mmr = number(row, "mmr", "ENTRY_TIER_UNKNOWN");
            BigDecimal maxLev = number(row, "maxLever", "ENTRY_TIER_UNKNOWN");
            if (mmr.signum() <= 0 || mmr.compareTo(ONE) >= 0 || maxLev.signum() <= 0) {
                throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 维持保证金率或最大杠杆无效");
            }
            // When two inclusive boundaries touch, apply the more conservative of both tiers.
            chosen = chosen == null ? new Tier(mmr, maxLev) : new Tier(chosen.mmr().max(mmr), chosen.maxLeverage().min(maxLev));
        }
        if (chosen == null) throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 交易所未提供覆盖本次张数的逐仓档位");
        return chosen;
    }

    /**
     * OKX Forced liquidation FAQ, USDT-margined futures. With contracts and face value divided out,
     * use the lower of the adverse fill and current mark divided by leverage for initial collateral.
     * Deduct the entry fee there and use MMR + taker on close.
     * Use adverse modeled entry slippage for each side. No extra isolated collateral is assumed.
     */
    static boolean liquidationSafe(Plan plan, int leverage, Tier tier, Mark mark) {
        if (leverage < 1 || tier.maxLeverage().compareTo(BigDecimal.valueOf(leverage)) < 0) return false;
        BigDecimal fee = plan.policy().feePct().movePointLeft(2);
        BigDecimal slip = plan.policy().slipPct().movePointLeft(2);
        boolean longSide = plan.longSide();
        BigDecimal fill = plan.entry().multiply(longSide ? ONE.add(slip) : ONE.subtract(slip));
        BigDecimal collateral = fill.min(mark.price()).divide(BigDecimal.valueOf(leverage), 24, RoundingMode.DOWN).subtract(fill.multiply(fee));
        BigDecimal closeRate = tier.mmr().add(fee);
        if (collateral.signum() <= 0 || fill.signum() <= 0 || closeRate.compareTo(ONE) >= 0) return false;
        BigDecimal liquidation = longSide
                ? fill.subtract(collateral).divide(ONE.subtract(closeRate), 24, RoundingMode.CEILING)
                : fill.add(collateral).divide(ONE.add(closeRate), 24, RoundingMode.FLOOR);
        BigDecimal buffer = plan.entry().multiply(plan.policy().liquidationBufferPct().movePointLeft(2));
        BigDecimal stopDistance = longSide ? plan.stop().subtract(liquidation) : liquidation.subtract(plan.stop());
        BigDecimal markDistance = longSide ? mark.price().subtract(liquidation) : liquidation.subtract(mark.price());
        boolean stopArmed = longSide ? mark.price().compareTo(plan.stop()) > 0 : mark.price().compareTo(plan.stop()) < 0;
        mark.requireFresh();
        return stopArmed && stopDistance.signum() > 0 && stopDistance.compareTo(buffer) >= 0
                && markDistance.signum() > 0 && markDistance.compareTo(buffer) >= 0;
    }

    private static BigDecimal number(JsonNode row, String field, String reason) {
        try {
            return new BigDecimal(row.path(field).asText(""));
        } catch (NumberFormatException ex) {
            throw new EntryRiskException(reason + ": 交易所缺少有效字段 " + field);
        }
    }

    private static JsonNode read(String reason, Supplier<JsonNode> request) {
        JsonNode root;
        try {
            root = request.get();
        } catch (SignalChanged stale) {
            throw stale;
        } catch (RuntimeException ex) {
            throw new EntryRiskException(reason + ": 读取交易所风控数据失败", ex);
        }
        if (root == null || !"0".equals(root.path("code").asText()) || !root.path("data").isArray()) {
            throw new EntryRiskException(reason + ": 交易所风控响应无效");
        }
        return root.path("data");
    }
}

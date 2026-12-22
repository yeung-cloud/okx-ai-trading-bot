package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.common.TradingDayResolver;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import static com.example.quant.agent.platform.AccountDayRisk.Position;

/**
 * Bounded local projections, never a permit. A component belongs to exactly one terminal.
 * Socket callbacks only enqueue the latest version. The worker reads immutable in-memory
 * observations, never the exchange, a repository, or an instrument rules loader.
 */
@Component
final class PreTradeRiskSnapshots {
    static final int MAX_OWNERS = 128;
    static final int MAX_BOOKS = 512;
    private static final int BOOK_TTL_SECONDS = 3;
    private static final int CHECK_TTL_SECONDS = 5;
    private final ExecutionPulse pulse;
    private final PrivateAccountSnapshots streams;
    private final TradingMode mode;
    private final Clock clock;
    private Map<String, Long> pending = new LinkedHashMap<>();
    private Map<String, BookUpdate> updates = new LinkedHashMap<>();
    private Map<String, Check> checks = new LinkedHashMap<>();
    private final Map<String, State> states = new LinkedHashMap<>();
    private final Map<String, Liquidity> books = new LinkedHashMap<>();
    private AutoCloseable subscription;
    private boolean closed;
    private final java.util.concurrent.ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor(job -> {
                Thread thread = new Thread(job,"pretrade-observations");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    PreTradeRiskSnapshots(ExecutionPulse pulse, PrivateAccountSnapshots streams, TradingProperties settings) {
        this(pulse, streams, settings.mode(), Clock.systemUTC());
    }

    PreTradeRiskSnapshots(ExecutionPulse pulse, PrivateAccountSnapshots streams, TradingMode mode, Clock clock) {
        this.pulse = pulse;
        this.streams = streams;
        this.mode = mode;
        this.clock = clock;
    }

    // availEq/availBal and eq are per-currency observations. Neither is REST totalEq.
    record Account(long epoch, long generation, long version, LocalDate day, Instant observedAt, Instant expiresAt,
                   BigDecimal usdtAvailable, BigDecimal usdtEquity, Map<Position,BigDecimal> held,
                   Map<Position,BigDecimal> working, int observedFills) {}
    record Liquidity(long marketVersion, Instant observedAt, Instant receivedAt, BigDecimal bid,
                     BigDecimal ask, BigDecimal bidDepth, BigDecimal askDepth) {}
    record Verified(Instant checkedAt, LocalDate day, String symbol, BigDecimal totalEquity,
                    BigDecimal singleBudget, BigDecimal dailyBudget, BigDecimal remainingBeforeEntry,
                    BigDecimal remainingAfterEntry, BigDecimal realized, BigDecimal reserved,
                    BigDecimal committed, BigDecimal workingNotional, BigDecimal projectedGross,
                    BigDecimal recentLedgerFunding, BigDecimal feePct, BigDecimal slipPct,
                    Instant quoteAt, OkxInstrumentRules rules, String positionsCheck, String ordersCheck) {
        String feeSlipStatus() { return feePct == null || slipPct == null ? "NET_ESTIMATE_ONLY" : "FROZEN_POLICY"; }
        String fundingStatus() { return recentLedgerFunding == null ? "UNKNOWN" : "RECENT_LEDGER_ONLY"; }
    }
    record View(String status, Account account, Liquidity liquidity, Verified verified,
                String liquidityStatus, String verificationStatus) {}
    private record BookUpdate(long marketVersion, MarketEvent.BookEvent book) {}
    private record State(Account account, Ticket ticket, Verified verified) {}
    record Ticket(String owner, String symbol, long marketVersion, Account account) {}
    private record Check(Ticket ticket, Instant checkedAt, LocalDate day, AccountDayRisk.Snapshot daily,
                         BigDecimal equity, BigDecimal single, BigDecimal budget, BigDecimal committed,
                         BigDecimal loss, BigDecimal working, BigDecimal gross, BigDecimal funding,
                         BigDecimal feePct, BigDecimal slipPct, Instant quoteAt, OkxInstrumentRules rules) {}

    @PostConstruct
    synchronized void start() {
        if (closed || subscription != null || !mode.writesEnabled()) return;
        subscription = pulse.subscribe(this::onPulse);
        // One repeating job, no timer per user or event. Coalesce bursts by user and symbol.
        worker.scheduleWithFixedDelay(this::drain,100,100,TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    synchronized void close() {
        closed = true;
        worker.shutdownNow();
        if (subscription != null) {
            try { subscription.close(); } catch (Exception ignored) { /* shutdown */ }
        }
        pending.clear();
        updates.clear();
        checks.clear();
        states.clear();
        books.clear();
    }

    void onPulse(ExecutionPulse.Trigger trigger) {
        if (trigger.owner() != null) {
            String owner = trigger.owner();
            if (!owns(owner,mode)) return;
            synchronized (this) {
                if (closed) return;
                states.remove(owner);
                checks.remove(owner);
                put(pending, owner, pulse.accountVersion(owner), MAX_OWNERS);
            }
        } else if (trigger.event() instanceof MarketEvent.BookEvent book) {
            synchronized (this) {
                if (closed) return;
                books.remove(book.symbol());
                // Only the trading feed's books5 observations, never research market data.
                if (book.bids() == null || book.asks() == null || book.bids().size() > 5 || book.asks().size() > 5
                        || !pulse.trusted(book.symbol())) {
                    updates.remove(book.symbol());
                    return;
                }
                put(updates, book.symbol(), new BookUpdate(pulse.marketVersion(book.symbol()),book), MAX_BOOKS);
            }
        }
    }

    private static <T> void put(Map<String,T> target, String key, T item, int capacity) {
        target.remove(key);
        if (target.size() >= capacity) target.remove(target.keySet().iterator().next());
        target.put(key,item);
    }

    void drain() {
        Map<String,Long> changed;
        Map<String,BookUpdate> market;
        Map<String,Check> verified;
        synchronized (this) {
            if (closed || pending.isEmpty() && updates.isEmpty() && checks.isEmpty()) return;
            // Swap ownership in constant time. No map iteration or feed lock on a submitter.
            changed = pending;
            market = updates;
            verified = checks;
            pending = new LinkedHashMap<>();
            updates = new LinkedHashMap<>();
            checks = new LinkedHashMap<>();
        }
        long start = System.nanoTime();
        changed.forEach((owner,epoch) -> {
            try { AuthUserContext.runAs(owner, () -> refresh(owner,epoch)); }
            catch (RuntimeException ignored) { /* invalid observations remain absent */ }
        });
        market.forEach((symbol,update) -> {
            try { refresh(symbol,update); }
            catch (RuntimeException ignored) { /* malformed book remains absent */ }
        });
        verified.forEach((owner,check) -> {
            try { AuthUserContext.runAs(owner, () -> complete(check)); }
            catch (RuntimeException ignored) { /* diagnostic only */ }
        });
        try { pulse.measure("risk_precompute",System.nanoTime()-start); }
        catch (RuntimeException ignored) { /* an observer cannot stop the next drain */ }
    }

    private void refresh(String owner,long epoch) {
        if (pulse.accountVersion(owner) != epoch) return;
        var live = streams.snapshot(owner,mode).orElse(null);
        if (live == null || live.mode() != mode || !owner.equals(live.owner()) || live.observedAt() == null) return;
        var account = project(live,epoch);
        synchronized (this) {
            if (closed || pending.containsKey(owner) || pulse.accountVersion(owner) != epoch) return;
            put(states,owner,new State(account,null,null),MAX_OWNERS);
        }
    }

    private static Account project(PrivateAccountSnapshots.Snapshot source, long epoch) {
        var held = new HashMap<Position, BigDecimal>();
        var working = new HashMap<Position, BigDecimal>();
        var balance = source.balances().get("USDT");
        Instant earliest = source.observedAt();
        BigDecimal available = null, equity = null;
        if (balance != null) {
            earliest = earlier(earliest,balance.observedAt());
            var fields = balance.fields();
            BigDecimal a = number(fields.get("availEq")), b = number(fields.get("availBal"));
            available = a == null ? b : b == null ? a : a.min(b);
            equity = number(fields.get("eq"));
        }
        for (var row : source.positions().values()) {
            var fields = row.fields();
            BigDecimal size = number(fields.get("pos"));
            if (size.signum() == 0) continue;
            earliest = earlier(earliest,row.observedAt());
            String side = fields.get("posSide");
            boolean buy = "net".equals(side) ? size.signum() > 0 : "long".equals(side);
            held.merge(new Position(fields.get("instId"),buy ? "buy" : "sell"), size.abs(), BigDecimal::add);
        }
        for (var row : source.orders().values()) {
            var fields = row.fields();
            if (!"live".equals(fields.get("state")) && !"partially_filled".equals(fields.get("state"))) continue;
            earliest = earlier(earliest,row.observedAt());
            BigDecimal remainder = number(fields.get("sz")).subtract(number(fields.get("accFillSz")));
            if (remainder.signum() > 0)
                working.merge(new Position(fields.get("instId"),fields.get("side")),remainder,BigDecimal::add);
        }
        return new Account(epoch,source.generation(),source.version(),day(source.receivedAt()),source.observedAt(),
                earliest.plus(source.ttl()),available,equity,Map.copyOf(held),Map.copyOf(working),source.fills().size());
    }

    private static BigDecimal number(String value) { return value == null ? null : new BigDecimal(value); }
    private static Instant earlier(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private static LocalDate day(Instant now) { return LocalDate.ofInstant(now, TradingDayResolver.BUSINESS_ZONE); }

    private void refresh(String symbol, BookUpdate update) {
        var book = update.book();
        BigDecimal bidDepth = depth(book.bids(),true);
        BigDecimal askDepth = depth(book.asks(),false);
        var bid = book.bids().get(0).price();
        var ask = book.asks().get(0).price();
        if (bid.compareTo(ask) >= 0) return;
        var result = new Liquidity(update.marketVersion(),book.eventTime(),book.receivedAt(),bid,ask,bidDepth,askDepth);
        synchronized (this) {
            if (!closed && !updates.containsKey(symbol) && fresh(result,symbol,clock.instant()))
                put(books,symbol,result,MAX_BOOKS);
        }
    }

    private static BigDecimal depth(List<MarketEvent.BookLevel> levels,boolean bid) {
        BigDecimal previous = null, total = BigDecimal.ZERO;
        for (var level : levels) {
            if (level.price().signum() <= 0 || level.size().signum() <= 0
                    || previous != null && (bid ? previous.compareTo(level.price()) <= 0
                    : previous.compareTo(level.price()) >= 0)) throw new IllegalArgumentException("BOOK_INVALID");
            previous = level.price();
            total = total.add(level.size());
        }
        return total;
    }

    private boolean fresh(Liquidity book,String symbol,Instant now) {
        return book != null && pulse.trusted(symbol) && pulse.marketVersion(symbol) == book.marketVersion()
                && !book.receivedAt().isAfter(now) && !book.observedAt().isAfter(book.receivedAt())
                && !book.observedAt().isBefore(now.minusSeconds(BOOK_TTL_SECONDS));
    }

    private boolean owns(String owner, TradingMode requested) {
        return mode.writesEnabled() && mode == requested && owner != null
                && owner.equals(AuthUserContext.currentUsername().orElse(null));
    }

    /** Never reads or waits on the socket from a verification. A new check retires its predecessor. */
    synchronized Ticket begin(String owner, TradingMode requested, String symbol) {
        if (closed || !owns(owner,requested)) return null;
        var state = states.get(owner);
        if (state == null || state.account.epoch != pulse.accountVersion(owner)) return null;
        checks.remove(owner);
        var ticket = new Ticket(owner,symbol,pulse.marketVersion(symbol),state.account);
        states.put(owner,new State(state.account,ticket,null));
        return ticket;
    }

    /** Only immutable facts leave this thread. Never retain the order, account key or intent. */
    synchronized void record(Ticket ticket, LocalDate day, AccountDayRisk.Snapshot daily,
                BigDecimal equity, BigDecimal single, BigDecimal budget, BigDecimal committed, BigDecimal loss,
                BigDecimal working, BigDecimal gross, BigDecimal funding, ExitPolicy costs, Instant quoteAt,
                OkxInstrumentRules rules) {
        if (closed || ticket == null || !owns(ticket.owner,mode)) return;
        State state = states.get(ticket.owner);
        if (state == null || state.ticket != ticket || ticket.account.epoch != pulse.accountVersion(ticket.owner)) return;
        put(checks,ticket.owner,new Check(ticket,clock.instant(),day,daily,equity,single,budget,committed,loss,
                working,gross,funding,costs == null ? null : costs.feePct(),costs == null ? null : costs.slipPct(),
                quoteAt,rules),MAX_OWNERS);
    }

    /** Compare only observed quantities. An empty WS map is not confirmation of a flat wallet. */
    private void complete(Check c) {
        Ticket ticket = c.ticket;
        // A socket replacement/expiry can occur without publishing another account pulse.
        // Reconcile on the worker before publishing even aggregate diagnostic counters.
        var current = snapshot(ticket.owner,mode,ticket.symbol);
        if (current.account != ticket.account || !pulse.trusted(ticket.symbol)
                || pulse.marketVersion(ticket.symbol) != ticket.marketVersion) return;
        BigDecimal remaining = c.budget.subtract(c.committed);
        var open = new HashMap<Position, BigDecimal>();
        for (var r : c.daily.remainders())
            open.merge(new Position(r.symbol(),r.side()),r.unfilled(),BigDecimal::add);
        var verified = new Verified(c.checkedAt,c.day,ticket.symbol,c.equity,c.single,c.budget,remaining,
                remaining.subtract(c.loss),c.daily.realized(),c.daily.reserved(),c.committed,c.working,c.gross,
                c.funding,c.feePct,c.slipPct,c.quoteAt,c.rules,
                compare(ticket.account.held,c.daily.holdings()),compare(ticket.account.working,open));
        synchronized (this) {
            State state = states.get(ticket.owner);
            if (closed || state == null || state.ticket != ticket || ticket.account.epoch != pulse.accountVersion(ticket.owner))
                return;
            states.put(ticket.owner,new State(ticket.account,ticket,verified));
        }
        pulse.count("risk_projection_checked");
        if ("DIFFERENT".equals(verified.positionsCheck)) pulse.count("risk_position_observation_difference");
        if ("DIFFERENT".equals(verified.ordersCheck)) pulse.count("risk_order_observation_difference");
    }

    private static String compare(Map<Position,BigDecimal> seen, Map<Position,BigDecimal> checked) {
        if (seen.isEmpty()) return "NOT_OBSERVED";
        if (seen.size() != checked.size()) return "DIFFERENT";
        for (var entry : seen.entrySet()) {
            var value = checked.get(entry.getKey());
            if (value == null || value.compareTo(entry.getValue()) != 0) return "DIFFERENT";
        }
        return "MATCHED_OBSERVATIONS";
    }

    /**
     * Diagnostic read only. Check the current private generation even without a pulse:
     * replacement, disconnect and reconciliation acknowledgements can occur without one.
     */
    View snapshot(String owner, TradingMode requested, String symbol) {
        if (!owns(owner,requested)) return new View("UNAVAILABLE",null,null,null,"UNAVAILABLE","UNAVAILABLE");
        State state;
        Liquidity book;
        synchronized (this) { state = states.get(owner); book = books.get(symbol); }
        var live = streams.snapshot(owner,mode).orElse(null);
        Instant now = clock.instant();
        String liquidityStatus = book == null ? "UNKNOWN" : !pulse.trusted(symbol) ? "UNTRUSTED"
                : fresh(book,symbol,now) ? "OBSERVED" : "STALE";
        if (!"OBSERVED".equals(liquidityStatus)) book = null;
        if (live == null || live.mode() != mode || !owner.equals(live.owner()))
            return new View("PRIVATE_UNKNOWN",null,book,null,liquidityStatus,"UNKNOWN");
        if (live.reconciliationRequired()) return new View(live.status(),null,book,null,liquidityStatus,live.status());
        if (state == null || state.account.epoch != pulse.accountVersion(owner)
                || state.account.generation != live.generation() || state.account.version != live.version())
            return new View("VERSION_UNKNOWN",null,book,null,liquidityStatus,"VERSION_UNKNOWN");
        var account = state.account;
        if (!account.day.equals(day(now)) || account.observedAt.isAfter(now) || account.expiresAt.isBefore(now))
            return new View("STALE",null,book,null,liquidityStatus,"STALE");
        var check = state.verified;
        String verificationStatus = check == null || !check.symbol.equals(symbol) ? "UNKNOWN"
                : !pulse.trusted(symbol) || pulse.marketVersion(symbol) != state.ticket.marketVersion ? "UNTRUSTED"
                : check.checkedAt.isAfter(now) || check.checkedAt.isBefore(now.minusSeconds(CHECK_TTL_SECONDS))
                || !check.day.equals(day(now)) || check.quoteAt != null
                && check.quoteAt.isBefore(now.minusSeconds(check.feePct == null ? 5 : 10)) ? "STALE"
                : "LAST_CHECK";
        return new View("OBSERVED",account,book,"LAST_CHECK".equals(verificationStatus) ? check : null,
                liquidityStatus,verificationStatus);
    }
}

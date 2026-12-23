package com.example.quant.agent.platform;

import com.example.quant.account.JpaOkxCredentialRepository;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionPulse.Trigger;
import com.example.quant.latency.ExecutionSpan;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore.PriceObservation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** WS callbacks only route immutable observations. All account reads and decisions run off the publisher. */
final class SingleSymbolEventDispatch implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolEventDispatch.class);
    private static final int PER_ACCOUNT = 32;
    private static final int CAPACITY = 512;
    private static final int ENTRY_WORKERS = 4;
    private static final int PROTECTION_WORKERS = 2;
    private static final int MAX_PAPER_QUOTES = 2048;
    private static final int OVERFLOW_EXTREMES = 128;

    record Route(Long id, String owner, String symbol, TradingAgentRunMode mode, long revision,
                 int version, int ttl, boolean protection, Long binding) {
        static Route of(TradingAgentEntity a, Long binding) {
            return new Route(a.getId(), a.getUserName(), normalize(a.getActiveSymbol()), a.getRunMode(),
                    a.getRevision(), a.getVersionNo(), a.getSignalTtlSeconds(), held(a), binding);
        }

        boolean matches(TradingAgentEntity a) {
            return id.equals(a.getId()) && owner.equals(a.getUserName()) && symbol.equals(normalize(a.getActiveSymbol()))
                    && mode == a.getRunMode() && a.getMode() == TradingAgentMode.SINGLE_SYMBOL && a.getArchivedAt() == null;
        }
    }

    // Only one worker at a time owns a handoff. The scheduler monitor transfers it to the next worker.
    enum MakerCheck { DUE, WAIT, OBSERVE }
    private record MakerWindow(String id, long due) {}

    record PaperQuote(Instant receivedAt, PriceObservation observation) {}

    // Preserve the exact sequence through normal bursts. When full, reserve a bounded
    // tail for the first receipt and successively wider extremes: for fixed TP/SL a price
    // inside an already tested interval cannot be the first touch. Signal any overload.
    private static final class PaperTape {
        final ArrayDeque<PaperQuote> receipts = new ArrayDeque<>();
        private BigDecimal low;
        private BigDecimal high;

        void add(PaperQuote quote) {
            if (receipts.size() >= MAX_PAPER_QUOTES) {
                var value = quote.observation().price();
                boolean rising = high == null || value.compareTo(high) > 0;
                if (low == null || value.compareTo(low) < 0) low = value;
                else if (!rising) return;
                if (rising) high = value;
                if (receipts.size() >= MAX_PAPER_QUOTES + OVERFLOW_EXTREMES) {
                    // Even a sustained rise cannot use up the space for an opposing stop.
                    // Keep both tail extremes in receipt order when individual steps no longer fit.
                    var last = receipts.removeLast();
                    var previous = receipts.removeLast();
                    int direction = last.observation().price().compareTo(previous.observation().price());
                    receipts.addLast((rising ? direction < 0 : direction > 0) ? last : previous);
                }
            }
            receipts.addLast(quote);
        }
    }

    private static final class Handoff {
        PaperTape paperQuotes;
        Function<TradingAgentEntity, AgentRunEntity> confirm;
        String scan;
        Runnable restore;
        ExecutionPulse.Window scope;
        long queuedAt;
        long retryAt;
        MakerCheck maker = MakerCheck.DUE;
        long beganMillis;
    }

    record Work(Route route, Trigger trigger, boolean protection, long marketVersion, long enqueuedAt, Handoff handoff) {
        Work(Route route, Trigger trigger, boolean protection, long marketVersion, long enqueuedAt) {
            this(route, trigger, protection, marketVersion, enqueuedAt, new Handoff());
        }

        Work(Route route, Trigger trigger, boolean protection, long marketVersion) {
            this(route, trigger, protection, marketVersion, System.nanoTime());
        }

        void propose(String scan, Function<TradingAgentEntity, AgentRunEntity> confirm) {
            if (protection || handoff.confirm != null) throw new IllegalStateException("INVALID_ENTRY_HANDOFF");
            handoff.scan = scan;
            handoff.confirm = confirm;
        }

        Iterable<PaperQuote> paperQuotes() {
            return handoff.paperQuotes == null ? List.of() : handoff.paperQuotes.receipts;
        }

        boolean confirming() { return handoff.restore != null; }
        boolean observeMaker() { return handoff.maker == MakerCheck.OBSERVE; }
        String scan() { return handoff.scan; }
        AgentRunEntity confirm(TradingAgentEntity current) { return handoff.confirm.apply(current); }

        Work forProtection() {
            return new Work(route, trigger, true, marketVersion, enqueuedAt);
        }

        private int ttlSeconds() { return Math.min(5, Math.max(1, route.ttl())); }

        private boolean withinDeadline() {
            long age = System.nanoTime() - trigger.receivedNanos();
            return age >= 0 && age <= TimeUnit.SECONDS.toNanos(ttlSeconds());
        }

        Instant expiresAt(Instant now) {
            // Timer wall time and nano time are sampled together in refresh(). Anchor its absolute
            // expiry there, including for a frozen replay clock. The send guard still checks both clocks.
            if ("TIMER".equals(trigger.cause()) && trigger.receivedAt() != null)
                return trigger.receivedAt().plusSeconds(ttlSeconds());
            long remaining = TimeUnit.SECONDS.toNanos(ttlSeconds()) - (System.nanoTime() - trigger.receivedNanos());
            Instant deadline = now.plusNanos(remaining);
            if (trigger.exchangeAt() == null || trigger.receivedAt() == null) return now;
            Instant event = trigger.exchangeAt().isBefore(trigger.receivedAt()) ? trigger.exchangeAt() : trigger.receivedAt();
            Instant end = event.plusSeconds(ttlSeconds());
            return end.isBefore(deadline) ? end : deadline;
        }

        boolean expired(Instant now) {
            return !protection && (System.nanoTime() - trigger.receivedNanos() > TimeUnit.SECONDS.toNanos(ttlSeconds())
                    || trigger.exchangeAt() != null && trigger.exchangeAt().isBefore(now.minusSeconds(ttlSeconds()))
                    || trigger.receivedAt() != null && trigger.receivedAt().isBefore(now.minusSeconds(ttlSeconds())));
        }

        boolean current(Instant now) {
            if (protection) return false;
            if (trigger.event() == null && !"TIMER".equals(trigger.cause())) return false;
            return fresh(trigger.exchangeAt(), now, ttlSeconds()) && fresh(trigger.receivedAt(), now, ttlSeconds())
                    && withinDeadline();
        }

        private static boolean fresh(Instant at, Instant now, int ttl) {
            return at != null && !at.isAfter(now) && !at.isBefore(now.minusSeconds(ttl));
        }
    }

    private record Directory(Map<String, List<Route>> symbols, Map<String, List<Route>> owners) {}
    private record TimerKey(Long agent, boolean maker) {}
    private record Due(Work work, long millis) {}
    private record Committed(Route before, Route after, long availableNanos) {}
    private final ExecutionPulse pulse;
    private final JpaOkxCredentialRepository bindings;
    private final Consumer<Work> process;
    private final Function<MarketEvent, PaperQuote> observePaper;
    private final AutoCloseable subscription;
    private volatile Directory directory = new Directory(Map.of(), Map.of());
    private final Queue entries = new Queue("single_entry");
    private final Queue protections = new Queue("single_protection");
    private final LinkedHashMap<String, Work> confirmations = new LinkedHashMap<>();
    private int confirming;
    private final Set<String> busy = new HashSet<>();
    private final Set<String> protectionServed = new HashSet<>();
    private final Map<TimerKey, Due> timers = new HashMap<>();
    private final Map<Long, MakerWindow> makers = new HashMap<>();
    private final Map<Long, Long> newlyHeld = new HashMap<>();
    private final Map<Long, Committed> waiting = new HashMap<>();
    private volatile boolean closed;

    boolean accepting() { return !closed; }

    SingleSymbolEventDispatch(ExecutionPulse pulse, JpaOkxCredentialRepository bindings, Consumer<Work> process) {
        this(pulse, bindings, process, event -> null);
    }

    SingleSymbolEventDispatch(ExecutionPulse pulse, JpaOkxCredentialRepository bindings, Consumer<Work> process,
                              Function<MarketEvent, PaperQuote> observePaper) {
        this.observePaper = observePaper;
        this.pulse = pulse;
        this.bindings = bindings;
        this.process = process;
        subscription = pulse.subscribe(this::onEvent);
        start(protections, PROTECTION_WORKERS);
        // Keep one lane free for exchange reports and due Maker cancellations during slow position reads.
        startWorker(protections, "urgent", true);
        start(entries, ENTRY_WORKERS);
    }

    private void start(Queue queue, int count) {
        for (int i = 0; i < count; i++) startWorker(queue, Integer.toString(i), false);
    }

    private void startWorker(Queue queue, String suffix, boolean reportsOnly) {
        Thread worker = new Thread(() -> run(queue, reportsOnly), queue.name + "-" + suffix);
        worker.setDaemon(true);
        worker.start();
    }

    static boolean held(TradingAgentEntity a) {
        return a.getPendingEntryJson() != null || a.getActivePositionSide() != null && !a.getActivePositionSide().isBlank();
    }

    private static String normalize(String symbol) {
        return symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
    }

    /** Called by the 2s fallback, never by a market or private socket thread. */
    void refresh(List<TradingAgentEntity> agents, Instant now) {
        var owners = new HashMap<String, List<Route>>();
        var symbols = new HashMap<String, List<Route>>();
        var generations = new HashMap<String, Long>();
        var ordinary = new ArrayList<Work>();
        var timer = new Trigger(null, null, "TIMER", null, now, now, System.nanoTime());
        // Enqueue existing exposure before any optional binding lookups for new entries.
        for (var a : agents) {
            if (a.getArchivedAt() != null || a.getId() == null || a.getUserName() == null
                    || a.getUserName().isBlank() || normalize(a.getActiveSymbol()).isEmpty()) continue;
            if (held(a)) {
                Route route = Route.of(a, null);
                register(route, symbols, owners);
                submit(new Work(route, timer, true, pulse.marketVersion(route.symbol())));
            } else if (!a.isExitOnly() && a.getRunMode() != TradingAgentRunMode.MANUAL_CONFIRM) {
                Route route = Route.of(a, null);
                ordinary.add(new Work(route, timer, false, pulse.marketVersion(route.symbol())));
            }
        }
        var revisions = new HashMap<Long, Long>();
        for (var task : ordinary) {
            var candidate = task.route();
            revisions.put(candidate.id(), candidate.revision());
            String owner = candidate.owner();
            if (candidate.mode() == TradingAgentRunMode.AUTO && !generations.containsKey(owner))
                generations.put(owner, binding(owner));
            var route = new Route(candidate.id(), owner, candidate.symbol(), candidate.mode(), candidate.revision(),
                    candidate.version(), candidate.ttl(), false, generations.get(owner));
            register(route, symbols, owners);
            submit(new Work(route, timer, false, task.marketVersion(), task.enqueuedAt()));
        }
        synchronized (this) {
            if (closed) return;
            directory = new Directory(symbols, owners);
            waiting.entrySet().removeIf(e -> revisions.getOrDefault(e.getKey(), Long.MAX_VALUE) >= e.getValue().after().revision());
            newlyHeld.entrySet().removeIf(entry -> revisions.getOrDefault(entry.getKey(), Long.MAX_VALUE) >= entry.getValue());
        }
    }

    private static void register(Route route, Map<String, List<Route>> symbols, Map<String, List<Route>> owners) {
        symbols.computeIfAbsent(route.symbol(), k -> new ArrayList<>()).add(route);
        owners.computeIfAbsent(route.owner(), k -> new ArrayList<>()).add(route);
    }

    List<Route> preparationRoutes() {
        return directory.owners().values().stream().flatMap(List::stream)
                .filter(route -> !route.protection()).sorted(java.util.Comparator.comparing(Route::id)).toList();
    }

    Long binding(String owner) {
        try {
            List<Long> ids = bindings.activeBindingIds(owner);
            return ids != null && ids.size() == 1 ? ids.get(0) : null;
        } catch (RuntimeException unavailable) {
            pulse.count("single_binding_unavailable");
            return null;
        }
    }

    /** A new entry may use only the registered revision and account generation, under the owner's lock. */
    boolean authorized(Work work, TradingAgentEntity current) {
        var route = work.route();
        return !work.protection() && route.matches(current) && route.revision() == current.getRevision()
                && route.version() == current.getVersionNo()
                && (route.mode() == TradingAgentRunMode.PAPER
                || route.binding() != null && route.binding().equals(binding(route.owner())));
    }

    private void onEvent(Trigger trigger) {
        var routes = directory;
        String symbol = normalize(trigger.symbol());
        boolean account = trigger.owner() != null;
        var targets = account ? routes.owners().get(trigger.owner()) : routes.symbols().get(symbol);
        if (targets == null) return;
        // A trust gap followed by a new snapshot cannot revive pre-gap signals.
        long version = account ? 0 : pulse.marketVersion(symbol);
        PaperQuote quote = null;
        boolean observed = false;
        for (Route route : targets) {
            if (!symbol.isEmpty() && !route.symbol().equals(symbol)) continue;
            Route target = account || route.protection() ? route : forNewEvent(route, trigger);
            // Check the as-of observation once per event, outside the scheduler monitor. The
            // protective worker may wake after the short price history has rolled past this tick.
            if (!observed && !account && route.mode() == TradingAgentRunMode.PAPER
                    && (trigger.event() instanceof MarketEvent.TickEvent || trigger.event() instanceof MarketEvent.TradeEvent)
                    && pulse.trusted(symbol) && (route.protection() || recentlyHeld(route.id()))) {
                try { quote = observePaper.apply(trigger.event()); }
                catch (RuntimeException unavailable) { pulse.count("single_paper_quote_unknown"); }
                observed = true;
            }
            long epoch = account && target.mode() == TradingAgentRunMode.PAPER
                    ? pulse.marketVersion(target.symbol()) : version;
            submit(new Work(target, trigger, account || target.protection(), epoch), quote);
        }
    }

    // Waiting for warm-up or a fresh quote persists an informational update. Only events received
    // after that write may use its new revision. Queued work and lock retries keep their original route.
    synchronized void waitingForMarket(Work task, TradingAgentEntity saved) {
        if (closed || task == null || task.protection() || saved == null) return;
        Route prior = task.route();
        if (!prior.matches(saved) || held(saved) || saved.getStatus() != TradingAgentStatus.RUNNING
                || saved.isExitOnly() || prior.version() != saved.getVersionNo() || prior.revision() >= saved.getRevision()) return;
        var current = Route.of(saved, prior.binding());
        var previous = waiting.get(prior.id());
        var original = previous != null && previous.after().equals(prior) ? previous.before() : prior;
        waiting.put(prior.id(), new Committed(original, current, System.nanoTime()));
    }

    private synchronized Route forNewEvent(Route route, Trigger trigger) {
        var latest = waiting.get(route.id());
        return latest != null && trigger.receivedNanos() - latest.availableNanos() >= 0 && latest.before().equals(route)
                ? latest.after() : route;
    }

    synchronized void heldNow(TradingAgentEntity a) {
        if (!closed && held(a)) {
            newlyHeld.put(a.getId(), a.getRevision());
            entries.promote(a.getUserName(), a.getId());
        }
    }

    synchronized MakerCheck makerCheck(Work work, String intent) {
        var window = makers.get(work.route().id());
        if (window == null || !window.id().equals(intent) || window.due() <= System.currentTimeMillis())
            return MakerCheck.DUE;
        var trigger = work.trigger();
        boolean report = trigger.owner() != null && switch (trigger.cause()) {
            case "FILL", "ORDER", "POSITION", "RESYNC" -> true;
            default -> false;
        };
        work.handoff.maker = report ? MakerCheck.OBSERVE : MakerCheck.WAIT;
        pulse.count(report ? "single_maker_early_report" : "single_maker_throttled");
        return work.handoff.maker;
    }

    synchronized void makerResolved(Long id) {
        makers.remove(id);
        if (timers.remove(new TimerKey(id, true)) != null) reportTimers();
    }

    void maker(TradingAgentEntity agent, long deadline) {
        maker(agent, "", deadline, null);
    }

    synchronized void maker(TradingAgentEntity a, String intent, long deadline, Work task) {
        if (closed) return;
        long millis = System.currentTimeMillis();
        var prior = makers.get(a.getId());
        if (prior != null && !prior.id().equals(intent)) {
            makerResolved(a.getId());
            prior = null;
        }
        // A private report can observe a fill early. Only the original deadline can repeat a cancellation.
        long due = deadline > millis || task != null && deadline > task.handoff.beganMillis ? deadline : millis + 1000;
        if (prior != null && (prior.due() > millis || task != null && task.handoff.maker != MakerCheck.DUE))
            due = prior.due();
        if (prior != null || makers.size() < CAPACITY) makers.put(a.getId(), new MakerWindow(intent, due));
        // The intentional Maker lifetime is not scheduler delay. Keep only lateness after the deadline.
        long eligible = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(due - millis);
        var trigger = new Trigger(a.getUserName(), a.getActiveSymbol(), "MAKER", null, null, null, eligible);
        defer(new Work(Route.of(a, null), trigger, true, 0, eligible), due);
    }

    synchronized void retry(Work work) {
        if (work.confirming()) {
            if (work.withinDeadline()) work.handoff.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(40);
            else ExecutionSpan.finish("REJECTED", "SIGNAL_EXPIRED");
            return;
        }
        defer(work, System.currentTimeMillis() + 40);
    }

    private void defer(Work work, long due) {
        if (closed) return;
        var id = new TimerKey(work.route().id(), "MAKER".equals(work.trigger().cause()));
        var previous = timers.get(id);
        if (previous == null && timers.size() >= CAPACITY) {
            pulse.count("single_timer_overflow");
            return;
        }
        if (previous != null && (previous.work().protection() && !work.protection()
                || previous.work().protection() == work.protection() && previous.millis() <= due)) return;
        timers.put(id, new Due(work, due));
        reportTimers();
        notifyAll();
    }

    private void reportTimers() {
        pulse.queue("single_timer", 0, timers.size(), CAPACITY);
    }

    // A timer (or account wake-up) may still be reading the position when two opposite
    // boundaries cross. Detach the receipts under the monitor, evaluate outside it.
    synchronized Iterable<PaperQuote> pendingPaperQuotes(Work current) {
        if (!current.protection() || current.route().mode() != TradingAgentRunMode.PAPER) return List.of();
        var pending = protections.waiting.get(current.route().owner());
        if (pending != null) {
            for (Work next : pending) {
                if (next.handoff.paperQuotes != null && next.marketVersion() == current.marketVersion()
                        && next.route().equals(current.route())) {
                    var receipts = next.handoff.paperQuotes.receipts;
                    next.handoff.paperQuotes = null;
                    return receipts;
                }
            }
        }
        return List.of();
    }

    private synchronized boolean recentlyHeld(Long id) { return newlyHeld.containsKey(id); }

    private void submit(Work work) { submit(work, null); }

    private synchronized void submit(Work work, PaperQuote quote) {
        if (closed) return;
        if (!work.protection() && newlyHeld.containsKey(work.route().id())) {
            work = work.forProtection();
        }
        var q = work.protection() ? protections : entries;
        if (quote != null && work.protection() && work.route().mode() == TradingAgentRunMode.PAPER)
            q.remember(work, quote);
        q.offer(work);
        notifyAll();
    }

    private void run(Queue queue, boolean reportsOnly) {
        for (;;) {
            Work work;
            try {
                work = take(queue, reportsOnly);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
            if (work == null) return;
            var r = work.route();
            boolean resumed = work.confirming();
            try {
                execute(queue, work, resumed);
            } catch (RuntimeException failure) {
                pulse.count(queue.name + "_failed");
                log.warn("Single symbol task failed agent={} cause={} failure={}",
                        r.id(), work.trigger().cause(), failure.getClass().getSimpleName());
            } finally {
                synchronized (this) {
                    busy.remove(r.owner());
                    if (resumed) confirming--;
                    if (queue == protections && !urgent(work) && pendingEntry(r.owner()))
                        protectionServed.add(r.owner());
                    queue.active--;
                    queue.report();
                    notifyAll();
                }
            }
        }
    }

    private void execute(Queue queue, Work work, boolean resumed) {
        var route = work.route();
        var handoff = work.handoff();
        var scope = resumed ? handoff.scope : pulse.begin(work.trigger(), route.owner(), route.id(), route.symbol(), work.protection());
        boolean transferred = false;
        try {
            if (resumed) {
                handoff.restore.run();
                handoff.retryAt = 0;
            }
            // A queued PAPER event may expire before reaching the engine's normal mode check.
            if (route.mode() == TradingAgentRunMode.PAPER) ExecutionSpan.paper();
            long wait = System.nanoTime() - (resumed ? handoff.queuedAt : work.enqueuedAt());
            pulse.measure(resumed ? "single_confirmation_wait" : queue.name + "_wait", wait);
            ExecutionSpan.stage("queue_wait", wait);
            if (closed && !work.protection()) {
                ExecutionSpan.finish("REJECTED", "DISPATCH_STOPPED");
                return;
            }
            handoff.beganMillis = System.currentTimeMillis();
            process.accept(work);
            if (handoff.confirm != null && (!resumed || handoff.retryAt != 0)) {
                transferred = park(work, scope);
                if (!transferred) ExecutionSpan.finish("REJECTED", closed ? "DISPATCH_STOPPED" : "CONFIRMATION_OVERFLOW");
            }
        } finally {
            if (!transferred) scope.close();
        }
    }

    // No user context, JDBC lease or account lock crosses the queue. At most one plan per account.
    private synchronized boolean park(Work work, ExecutionPulse.Window scope) {
        if (closed) return false;
        String owner = work.route().owner();
        if (confirmations.size() >= CAPACITY || confirmations.containsKey(owner)) {
            pulse.count("single_confirmation_overflow");
            return false;
        }
        var handoff = work.handoff();
        handoff.restore = ExecutionSpan.suspend();
        handoff.scope = scope;
        handoff.queuedAt = System.nanoTime();
        confirmations.put(owner, work);
        return true;
    }

    // Private order/fill/position evidence and a Maker deadline always take precedence. Ordinary
    // holding prices get the first turn, then alternate with another symbol of the same owner.
    private static boolean privateReport(Work work) {
        return work.trigger().owner() != null && !"BALANCE".equals(work.trigger().cause());
    }

    private static boolean urgent(Work work) {
        return privateReport(work) || work.trigger().event() instanceof MarketEvent.CandleEvent candle && candle.confirmed();
    }

    private boolean pendingEntry(String owner) {
        return confirmations.containsKey(owner) || entries.waiting.containsKey(owner);
    }

    private boolean protectionFirst(String owner) {
        var pending = protections.waiting.get(owner);
        return pending != null && (!protectionServed.contains(owner) || urgent(pending.getFirst()));
    }

    private boolean entryTurn(String owner) {
        // Do not leave the protection lane idle if the entry workers or the account lock are occupied.
        if (entries.active >= ENTRY_WORKERS || !pendingEntry(owner) || protectionFirst(owner)) return false;
        var candidate = confirmations.get(owner);
        return candidate == null || candidate.handoff.retryAt == 0 || System.nanoTime() >= candidate.handoff.retryAt;
    }

    private Work nextConfirmation(boolean overdue) {
        long now = System.nanoTime();
        var it = confirmations.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var h = entry.getValue().handoff();
            if (busy.contains(entry.getKey()) || protectionFirst(entry.getKey())) continue;
            if (!closed && (h.retryAt != 0 && now - h.retryAt < 0
                    || overdue && now - h.queuedAt < TimeUnit.MILLISECONDS.toNanos(10))) continue;
            it.remove();
            return entry.getValue();
        }
        return null;
    }

    private synchronized Work take(Queue queue, boolean reportsOnly) throws InterruptedException {
        // Suspended scopes are closed on clean worker threads even if shutdown begins in another live span.
        while (!closed || queue == entries && !confirmations.isEmpty()) {
            long waitMillis = 0;
            if (queue == protections) {
                long now = System.currentTimeMillis();
                var ready = new ArrayList<Work>();
                var iterator = timers.values().iterator();
                while (iterator.hasNext()) {
                    var due = iterator.next();
                    long remaining = due.millis() - now;
                    if (remaining <= 0) {
                        iterator.remove();
                        ready.add(due.work());
                    } else if (waitMillis == 0 || remaining < waitMillis) {
                        waitMillis = remaining;
                    }
                }
                for (Work work : ready) submit(work);
                if (!ready.isEmpty()) reportTimers();
                if (!ready.isEmpty()) continue; // an overflowing protection queue may have deferred a wake-up
            }
            // Let a burst enter the strategy before occupying workers with slower account reads.
            // Bound that preference so a continuous stream cannot starve already evaluated candidates.
            Work work = queue == entries ? nextConfirmation(true) : null;
            if (work == null) work = queue.poll(reportsOnly);
            if (work == null && queue == entries) {
                work = nextConfirmation(false);
                if (work == null && confirmations.values().stream().anyMatch(w -> w.handoff.retryAt != 0))
                    waitMillis = 40;
            }
            if (work != null) {
                if (work.confirming()) confirming++;
                if (queue == entries) protectionServed.remove(work.route().owner());
                busy.add(work.route().owner());
                queue.active++;
                queue.report();
                return work;
            }
            wait(waitMillis);
        }
        return null;
    }

    @Override public synchronized void close() {
        closed = true;
        try { subscription.close(); }
        catch (Exception ignored) { pulse.count("single_unsubscribe_failed"); }
        directory = new Directory(Map.of(), Map.of());
        entries.clear();
        protections.clear();
        timers.clear();
        reportTimers();
        makers.clear();
        newlyHeld.clear();
        protectionServed.clear();
        waiting.clear();
        notifyAll();
    }

    /** One turn per owner. A queued protection always precedes another entry for that owner. */
    private final class Queue {
        private final String name;
        private final LinkedHashMap<String, ArrayDeque<Work>> waiting = new LinkedHashMap<>();
        private int size;
        private int active;

        private Queue(String name) { this.name = name; }

        private void report() {
            pulse.queue(name, active, size, CAPACITY);
            if (this == entries) pulse.queue("single_confirmation", confirming, confirmations.size(), CAPACITY);
        }

        private Work poll(boolean reportsOnly) {
            var it = waiting.entrySet().iterator();
            while (it.hasNext()) {
                var slot = it.next();
                String owner = slot.getKey();
                if (busy.contains(owner) || this == entries && (protectionFirst(owner) || confirmations.containsKey(owner))
                        || this == protections && entryTurn(owner)) continue;
                var pending = slot.getValue();
                if (reportsOnly && !privateReport(pending.getFirst())) continue;
                it.remove();
                Work next = pending.removeFirst();
                if (!pending.isEmpty()) waiting.put(owner, pending);
                size--;
                return next;
            }
            return null;
        }

        private void clear() {
            waiting.clear();
            size = 0;
            report();
        }

        private void promote(String owner, Long id) {
            var pending = waiting.get(owner);
            if (pending == null) return;
            var iterator = pending.iterator();
            while (iterator.hasNext()) {
                Work work = iterator.next();
                if (id.equals(work.route().id())) {
                    iterator.remove();
                    size--;
                    protections.offer(work.forProtection());
                }
            }
            if (pending.isEmpty()) waiting.remove(owner);
            report();
        }

        // A burst has many observations but only one current position. Attach its receipt
        // sequence to the first pending market task for this route. No global tape or I/O.
        // Once polled, the worker owns this bounded sequence and later events start a new one.
        private void remember(Work incoming, PaperQuote quote) {
            Work carrier = incoming;
            var pending = waiting.get(incoming.route().owner());
            if (pending != null) {
                for (Work prior : pending) {
                    if (prior.trigger().event() != null && prior.marketVersion() == incoming.marketVersion()
                            && prior.route().equals(incoming.route())) {
                        carrier = prior;
                        break;
                    }
                }
            }
            var handoff = carrier.handoff;
            if (handoff.paperQuotes == null) handoff.paperQuotes = new PaperTape();
            if (handoff.paperQuotes.receipts.size() >= MAX_PAPER_QUOTES) pulse.count("single_paper_quote_overflow");
            handoff.paperQuotes.add(quote);
        }

        private void offer(Work work) {
            String owner = work.route().owner();
            var pending = waiting.get(owner);
            // Private notifications carry no fill data. An identical queued read (not an active one)
            // already reconciles the complete, current ledger. Keep different causes and agents separate.
            boolean wake = work.protection() && work.trigger().event() == null;
            if (work.protection() && pending != null && equivalentHoldingQuote(pending.peekLast(), work)) {
                // Retain every actual price/depth transition. One read suffices for identical consecutive quotes.
                var prior = pending.removeLast();
                work.handoff.paperQuotes = prior.handoff.paperQuotes;
                pending.addLast(work);
                pulse.count(name + "_duplicate_quote");
                return;
            }
            if (wake && pending != null && pending.stream().anyMatch(other -> other.route().id().equals(work.route().id())
                    && other.trigger().cause().equals(work.trigger().cause()))) {
                pulse.count(name + "_duplicate_wakeup");
                return;
            }
            if (pending != null && (pending.size() >= PER_ACCOUNT || size >= CAPACITY)) {
                Work replace = redundant(pending, work);
                if (replace != null) {
                    pending.remove(replace);
                    size--;
                    pulse.count(name + "_coalesced");
                }
            }
            if (size >= CAPACITY || pending != null && pending.size() >= PER_ACCOUNT) {
                pulse.count(name + "_overflow");
                if (wake) defer(work, System.currentTimeMillis() + 40);
                return;
            }
            if (pending == null) {
                pending = new ArrayDeque<>();
                waiting.put(owner, pending);
            }
            if (wake && !"TIMER".equals(work.trigger().cause()) && !"BALANCE".equals(work.trigger().cause()))
                pending.addFirst(work);
            else pending.addLast(work);
            size++;
            report();
        }
    }

    private static boolean equivalentHoldingQuote(Work prior, Work next) {
        if (prior == null || !prior.route().equals(next.route()) || prior.marketVersion() != next.marketVersion()) return false;
        var previous = prior.trigger().event();
        var update = next.trigger().event();
        if (previous instanceof MarketEvent.TickEvent a && update instanceof MarketEvent.TickEvent b)
            return java.util.Objects.equals(a.lastPrice(), b.lastPrice()) && java.util.Objects.equals(a.bidPrice(), b.bidPrice())
                    && java.util.Objects.equals(a.askPrice(), b.askPrice()) && java.util.Objects.equals(a.volume24h(), b.volume24h());
        if (previous instanceof MarketEvent.BookEvent a && update instanceof MarketEvent.BookEvent b)
            return java.util.Objects.equals(a.bids(), b.bids()) && java.util.Objects.equals(a.asks(), b.asks());
        return previous instanceof MarketEvent.MarkEvent a && update instanceof MarketEvent.MarkEvent b
                && java.util.Objects.equals(a.price(), b.price());
    }

    private static final class Range {
        private Work low;
        private Work high;

        void observe(Work work, BigDecimal value) {
            if (low == null || value.compareTo(price(low.trigger().event())) < 0) low = work;
            if (high == null || value.compareTo(price(high.trigger().event())) > 0) high = work;
        }

        boolean contains(Work work) { return work == low || work == high; }
    }

    // A mark, a traded price and a candle close do not trigger the same checks. Keep their
    // extremes separately, plus the first observation, closed bars and private wake-ups.
    private static Work redundant(ArrayDeque<Work> pending, Work incoming) {
        Work first = null;
        Range trades = new Range(), marks = new Range(), candles = new Range();
        for (Work w : pending) {
            var event = w.trigger().event();
            if (event == null || !w.route().id().equals(incoming.route().id())) continue;
            if (first == null) first = w;
            var value = price(event);
            if (value == null) continue;
            if (event instanceof MarketEvent.MarkEvent) marks.observe(w, value);
            else if (event instanceof MarketEvent.CandleEvent) candles.observe(w, value);
            else trades.observe(w, value);
        }
        for (Work w : pending) {
            if (w != first && !trades.contains(w) && !marks.contains(w) && !candles.contains(w)
                    && w.handoff.paperQuotes == null && w.trigger().event() != null
                    && w.route().id().equals(incoming.route().id())
                    && !(w.trigger().event() instanceof MarketEvent.CandleEvent c && c.confirmed())) return w;
        }
        return null;
    }

    static BigDecimal price(MarketEvent event) {
        if (event instanceof MarketEvent.TickEvent tick) return tick.lastPrice();
        if (event instanceof MarketEvent.TradeEvent trade) return trade.price();
        if (event instanceof MarketEvent.MarkEvent mark) return mark.price();
        if (event instanceof MarketEvent.CandleEvent bar) return bar.close();
        return null;
    }
}

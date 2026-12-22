package com.example.quant.latency;

import com.example.quant.realtime.event.MarketEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * Local handoff only. Subscribers enqueue bounded work without looking up an account,
 * claiming an order or accessing a database. Each terminal owns its listeners and health.
 */
@Component
public final class ExecutionPulse {
    public record Trigger(String owner, String symbol, String cause, MarketEvent event,
                          Instant exchangeAt, Instant receivedAt, long receivedNanos) {}
    public interface Window extends AutoCloseable { @Override void close(); }
    public interface Observer {
        default Window begin(Trigger event, String owner, Long agent, String symbol, boolean protection) { return () -> {}; }
        default void marketTime(Instant exchange, Instant local) {}
        default void clock(long offset, long uncertainty, Instant at) {}
        default void measure(String phase, long elapsedNanos) {}
        default void measureFor(String owner,String phase,long elapsedNanos) { measure(phase,elapsedNanos); }
        default void countFor(String owner,String code) { count(code); }
        default void research(String status) {}
        default void count(String code) {}
        default void queue(String name, int active, int size, int capacity) {}
    }
    private final CopyOnWriteArrayList<Consumer<Trigger>> subscribers = new CopyOnWriteArrayList<>();
    private record Trust(long epoch, String failure) {}
    // Fixed names and terminal-owned executors, registered once before accepting work.
    // Sample on dashboard reads. Socket threads never have to inspect pool locks.
    private final Map<String,Runnable> queueProbes = new ConcurrentHashMap<>();

    public void watch(String name,ThreadPoolExecutor... pools) {
        var lanes = List.of(pools);
        int capacity = lanes.stream().mapToInt(p -> p.getQueue().size()+p.getQueue().remainingCapacity()).sum();
        queueProbes.put(name, () -> {
            int active = 0;
            int size = 0;
            for (var lane : lanes) {
                active += lane.getActiveCount();
                size += lane.getQueue().size();
            }
            queue(name,active,size,capacity);
        });
    }

    public void watchBacklog(String name,java.util.function.IntSupplier depth,int capacity) {
        queueProbes.put(name, () -> queue(name,0,depth.getAsInt(),capacity));
    }

    void sampleQueues() { queueProbes.values().forEach(this::diagnose); }

    private final ConcurrentHashMap<String, Trust> markets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> accountVersions = new ConcurrentHashMap<>();
    private volatile Observer observer = new Observer() {};
    private final java.util.concurrent.atomic.LongAdder diagnosticFailures = new java.util.concurrent.atomic.LongAdder();

    public long diagnosticFailures() { return diagnosticFailures.sum(); }

    private void diagnose(Runnable operation) {
        try { operation.run(); }
        catch (RuntimeException unavailable) { diagnosticFailures.increment(); }
    }

    public void observe(Observer target) { observer = java.util.Objects.requireNonNull(target); }

    public AutoCloseable subscribe(Consumer<Trigger> listener) {
        subscribers.addIfAbsent(listener);
        return () -> subscribers.remove(listener);
    }

    public void market(MarketEvent event) { market(event, System.nanoTime()); }

    public void market(MarketEvent event, long receivedNanos) {
        if (event == null || event.symbol() == null) return;
        if (!(event instanceof MarketEvent.CandleEvent)) diagnose(() -> observer.marketTime(event.eventTime(), event.receivedAt()));
        String cause = event instanceof MarketEvent.BookEvent ? "BOOK"
                : event instanceof MarketEvent.TradeEvent ? "TRADE"
                : event instanceof MarketEvent.CandleEvent ? "CANDLE"
                : event instanceof MarketEvent.MarkEvent ? "MARK" : "TICK";
        publish(new Trigger(null, event.symbol(), cause, event, event.eventTime(), event.receivedAt(), receivedNanos));
    }

    public void account(String owner, String symbol, String cause, Instant exchangeAt, Instant receivedAt) {
        if (owner == null || owner.isBlank() || cause == null || cause.isBlank()) return;
        accountVersions.merge(owner, 1L, Long::sum);
        publish(new Trigger(owner, symbol, cause, null, exchangeAt, receivedAt, System.nanoTime()));
    }

    /** Fence outstanding checks without creating a fill, balance change or recovery request. */
    public void invalidateAccount(String owner) {
        if (owner != null && !owner.isBlank()) accountVersions.merge(owner, 1L, Long::sum);
    }

    public long accountVersion(String owner) { return owner == null ? 0L : accountVersions.getOrDefault(owner, 0L); }
    public void clock(long offset, long uncertainty, Instant at) { diagnose(() -> observer.clock(offset, uncertainty, at)); }

    private void publish(Trigger trigger) {
        for (var callback : subscribers) {
            try { callback.accept(trigger); }
            catch (RuntimeException unavailable) { count("event_listener_failure"); }
        }
    }

    public void marketTrust(String symbol, boolean trusted, String reason) {
        if (symbol == null || symbol.isBlank()) return;
        markets.compute(symbol, (ignored, last) -> {
            boolean wasTrusted = last == null || last.failure == null;
            if (trusted == wasTrusted) return last;
            return new Trust(last == null ? 1 : last.epoch + 1,
                    trusted ? null : reason == null ? "UNVERIFIED" : reason);
        });
    }

    public boolean trusted(String symbol) {
        if (symbol == null) return false;
        Trust state = markets.get(symbol);
        return state == null || state.failure == null;
    }

    public long marketVersion(String symbol) {
        Trust state = symbol == null ? null : markets.get(symbol);
        return state == null ? 0L : state.epoch;
    }

    public Map<String,String> unavailable() {
        Map<String,String> blocked = new java.util.HashMap<>();
        markets.forEach((symbol, trust) -> {
            if (trust.failure != null) blocked.put(symbol, trust.failure);
        });
        return Map.copyOf(blocked);
    }

    public Window begin(Trigger trigger, String owner, Long agentId, String symbol, boolean protection) {
        try {
            var scope = observer.begin(trigger, owner, agentId, symbol, protection);
            return () -> diagnose(scope::close);
        } catch (RuntimeException unavailable) {
            diagnosticFailures.increment();
            return () -> {};
        }
    }
    public void measure(String phase, long elapsedNanos) {
        if (elapsedNanos >= 0) diagnose(() -> observer.measure(phase, elapsedNanos));
    }
    /** Attribute background work without installing the owner's credentials or permissions on the worker. */
    public void measureFor(String owner,String phase,long elapsedNanos) {
        if (owner != null && !owner.isBlank() && elapsedNanos >= 0) diagnose(() -> observer.measureFor(owner,phase,elapsedNanos));
    }
    public void countFor(String owner,String code) {
        if (owner != null && !owner.isBlank()) diagnose(() -> observer.countFor(owner,code));
    }
    public void research(String status) { diagnose(() -> observer.research(status)); }
    public void count(String code) { diagnose(() -> observer.count(code)); }
    public void queue(String name, int active, int size, int capacity) { diagnose(() -> observer.queue(name, active, size, capacity)); }
}

package com.example.quant.task;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionPulse.Trigger;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Independent recovery workers. No TaskScheduler bean is exposed to unrelated scheduled jobs. */
@Component
final class RecoveryDispatch implements AutoCloseable {
    private static final Set<String> CAUSES = Set.of("ORDER", "FILL", "POSITION", "RESYNC");
    private final ExecutionPulse pulse;
    private final AgentProperties settings;
    private final AutoTradeRecoveryTask task;
    private final int capacity;
    private final int workers;
    private final Lane urgent = new Lane("recovery_event", true);
    private final Lane periodic = new Lane("recovery_timer", false);
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(
            r -> thread("recovery-clock", r));
    private final AtomicBoolean rescan = new AtomicBoolean();
    private volatile boolean closed;
    private AutoCloseable subscription;

    @Autowired
    RecoveryDispatch(ExecutionPulse pulse, AgentProperties settings, AutoTradeRecoveryTask task) {
        this(pulse, settings, task, 2, 256);
    }

    RecoveryDispatch(ExecutionPulse pulse, AgentProperties settings, AutoTradeRecoveryTask task,
                     int workers, int capacity) {
        this.pulse = pulse;
        this.settings = settings;
        this.task = task;
        this.workers = workers;
        this.capacity = capacity;
    }

    private static Thread thread(String name, Runnable runnable) {
        Thread t = new Thread(runnable, name);
        t.setDaemon(true);
        return t;
    }

    @Order(-1)
    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (closed || subscription != null || !settings.recovery().enabled()) return;
        int interval = Math.max(1, settings.recovery().intervalSeconds());
        subscription = pulse.subscribe(this::wake);
        urgent.start();
        periodic.start();
        clock.scheduleAtFixedRate(this::scan, interval, interval, TimeUnit.SECONDS);
    }

    private void wake(Trigger event) {
        if (closed || event.owner() == null || !CAUSES.contains(event.cause())
                || AuthUserContext.currentUsername().filter(event.owner()::equals).isEmpty()) return;
        if (!urgent.offer(event) && !closed && rescan.compareAndSet(false, true)) {
            // Never execute recovery on a socket thread. Overflow requests a single early durable sweep.
            clock.schedule(() -> {
                try { scan(); }
                finally { rescan.set(false); }
            }, 1, TimeUnit.SECONDS);
        }
    }

    void scan() {
        if (closed) return;
        try {
            task.forEachScheduledOwner(owner -> {
                Instant now = Instant.now();
                periodic.offer(new Trigger(owner, null, "TIMER", null, now, now, System.nanoTime()));
            });
        } catch (RuntimeException failure) {
            pulse.count("recovery_discovery_failed");
            task.reportFailure(null, failure);
        }
    }

    @EventListener
    void rebound(OkxAccountBoundEvent event) { invalidate(event.username()); }

    @EventListener
    void revoked(OkxAccountUnboundEvent event) { invalidate(event.username()); }

    private void invalidate(String owner) {
        urgent.invalidate(owner);
        periodic.invalidate(owner);
    }

    @PreDestroy
    @Override public synchronized void close() {
        closed = true;
        clock.shutdown();
        urgent.close();
        periodic.close();
        if (subscription != null) {
            try { subscription.close(); }
            catch (Exception ex) { pulse.count("recovery_unsubscribe_failed"); }
        }
    }

    private static final class Ticket {
        private volatile boolean valid = true;
        private boolean running;
        private Trigger next;
        private long retryAt;
    }

    private record Turn(Ticket ticket, Trigger event) {}

    // Each turn re-reads the entire owner's durable ledger and REST state. A wake-up while a read
    // is in progress always reserves a follow-up turn; it cannot be consumed by that earlier read.
    private final class Lane {
        private final String name;
        private final boolean privatePulse;
        private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();
        private int active;

        private Lane(String name, boolean privatePulse) {
            this.name = name;
            this.privatePulse = privatePulse;
        }

        private void start() {
            for (int i = 0; i < workers; i++) thread(name + "-" + i, this::run).start();
        }

        private synchronized boolean offer(Trigger event) {
            String owner = event.owner();
            while (!closed && !tickets.containsKey(owner) && tickets.size() >= capacity) {
                if (privatePulse) {
                    pulse.count(name + "_overflow");
                    return false;
                }
                // Only the dedicated clock can backpressure here. No scheduled owner is discarded.
                try { wait(); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return false; }
            }
            if (closed) return false;
            Ticket ticket = tickets.computeIfAbsent(owner, ignored -> new Ticket());
            if (ticket.next != null) pulse.count(name + "_coalesced");
            else ticket.next = event;
            report();
            notifyAll();
            return true;
        }

        private synchronized Turn take() throws InterruptedException {
            while (!closed) {
                long waitNanos = Long.MAX_VALUE;
                for (var ticket : tickets.values()) {
                    if (ticket.running) continue;
                    long delay = ticket.retryAt == 0 ? 0 : ticket.retryAt - System.nanoTime();
                    if (delay > 0) {
                        waitNanos = Math.min(waitNanos, delay);
                        continue;
                    }
                    Trigger event = ticket.next;
                    ticket.next = null;
                    ticket.running = true;
                    active++;
                    report();
                    return new Turn(ticket, event);
                }
                if (waitNanos == Long.MAX_VALUE) wait();
                else TimeUnit.NANOSECONDS.timedWait(this, waitNanos);
            }
            return null;
        }

        private void run() {
            while (!closed) {
                Turn turn;
                try { turn = take(); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                if (turn == null) return;
                Trigger event = turn.event();
                boolean retry = false;
                try (var scope = pulse.begin(event, event.owner(), null, event.symbol(), true)) {
                    pulse.measure(name + "_wait", System.nanoTime() - event.receivedNanos());
                    retry = !task.recoverDispatched(event.owner(), privatePulse, () -> !closed && turn.ticket().valid);
                } catch (RuntimeException failure) {
                    pulse.count(name + "_failed");
                    task.reportFailure(event.owner(), failure);
                } finally {
                    finish(turn, retry);
                }
            }
        }

        private synchronized void finish(Turn turn, boolean retry) {
            active--;
            Ticket ticket = turn.ticket();
            String owner = turn.event().owner();
            if (tickets.remove(owner, ticket) && !closed) {
                ticket.running = false;
                if (retry) {
                    pulse.count(name + "_busy");
                    if (ticket.next == null) ticket.next = turn.event();
                }
                ticket.retryAt = retry ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100) : 0;
                if (ticket.next != null) tickets.put(owner, ticket);
            }
            report();
            notifyAll();
        }

        private synchronized void invalidate(String owner) {
            Ticket removed = tickets.remove(owner);
            if (removed != null) removed.valid = false;
            notifyAll();
        }

        private synchronized void close() {
            tickets.clear();
            report();
            notifyAll();
        }

        private void report() {
            pulse.queue(name, active, Math.max(0, tickets.size() - active), capacity);
        }
    }
}

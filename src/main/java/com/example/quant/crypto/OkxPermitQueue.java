package com.example.quant.crypto;

import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionSpan;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.github.resilience4j.ratelimiter.internal.AtomicRateLimiter;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One queue per OKX admission limit. Do not reserve future periods in request arrival order:
 * a protective request arriving after a scan gets the next available permission. Each grant
 * still consumes exactly one permit from the original limiter, including retries.
 */
final class OkxPermitQueue {
    private static final int LANE_LIMIT = 256;
    private final RateLimiter limiter;
    private final long timeout;
    // Fixed upper bound. A collision can only make two UIDs share a smaller allowance.
    // A UID has the same slot for every API key and for the entire process lifetime.
    private final RateLimiter[] scoped;
    private final ReentrantLock gate = new ReentrantLock();
    // Per-endpoint rolling limit in addition to the matching fixed-window limiter.
    private final int rollingLimit;
    private static final long PERIOD = TimeUnit.SECONDS.toNanos(2);
    private record Grant(String account,long at) {}
    private record Ticket(Condition wake,String account) {}
    private final ArrayDeque<Grant> reads = new ArrayDeque<>();
    private final ArrayDeque<Ticket> urgent = new ArrayDeque<>();
    private final ArrayDeque<Ticket> normal = new ArrayDeque<>();
    private final AtomicInteger waiting = new AtomicInteger();

    OkxPermitQueue(RateLimiter limiter) {
        this(limiter,20); // GET /trade/orders-algo-pending per UID
    }

    OkxPermitQueue(RateLimiter limiter, int rollingLimit) {
        this(limiter, rollingLimit, false);
    }

    OkxPermitQueue(RateLimiter limiter, int rollingLimit, boolean byUid) {
        this.scoped = byUid ? new RateLimiter[256] : null;
        this.rollingLimit = rollingLimit;
        this.limiter = limiter;
        this.timeout = limiter.getRateLimiterConfig().getTimeoutDuration().toNanos();
    }

    // A hint for optional public refreshes only. The request must still acquire its normal permit.
    boolean idleCapacity() {
        return waiting.get() == 0 && limiter.getMetrics().getAvailablePermissions()
                > limiter.getRateLimiterConfig().getLimitForPeriod() / 2;
    }

    void monitor(ExecutionPulse pulse,String name) {
        pulse.watchBacklog(name, waiting::get, LANE_LIMIT*2);
    }

    void acquire(boolean protect, ExecutionPulse pulse,String identity) {
        acquire(protect,pulse,identity,false);
    }

    void acquire(boolean protect, ExecutionPulse pulse, String identity, boolean limitedRead) {
        String account = scoped == null || identity == null || identity.isEmpty() ? identity
                : Integer.toString(Math.floorMod(identity.hashCode(), scoped.length));
        long started = System.nanoTime();
        boolean delayed = false;
        boolean full = false;
        try {
            gate.lockInterruptibly();
            try {
                if (limitedRead) OkxEntryRead.nanos();
                var lane = protect ? urgent : normal;
                long now = System.nanoTime();
                if (lane.isEmpty() && (protect || urgent.isEmpty()) && untilAllowed(account,now)==0 && take(account)) return;
                delayed = true;
                full = lane.size() >= LANE_LIMIT;
                if (full || timeout <= 0) throw rejected();
                Ticket ticket = new Ticket(gate.newCondition(),account);
                lane.addLast(ticket);
                waiting.incrementAndGet();
                try {
                    for (;;) {
                        now = System.nanoTime();
                        long remaining = timeout - (now-started);
                        if (limitedRead) remaining = Math.min(remaining,OkxEntryRead.nanos());
                        if (remaining <= 0) throw rejected();
                        long due = untilAllowed(account,now);
                        if (due == 0 && head(now) == ticket) {
                            if (take(account)) return;
                            due = untilRefresh(budget(account));
                        }
                        // The leader can take the last rolling slot before this follower
                        // is signalled. Re-evaluate at the earliest possible release even
                        // if no one is eligible to signal us when that leader leaves.
                        if (due == 0 && account != null) {
                            due = reads.isEmpty() ? PERIOD : Math.max(1L,PERIOD-(now-reads.getFirst().at()));
                        }
                        long left = ticket.wake().awaitNanos(due > 0 ? Math.min(remaining,due) : remaining);
                        if (left <= 0 && limitedRead) OkxEntryRead.nanos();
                    }
                } finally {
                    lane.removeFirstOccurrence(ticket);
                    waiting.decrementAndGet();
                    var next = head(System.nanoTime());
                    if (next != null) next.wake().signal();
                }
            } finally {
                gate.unlock();
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw rejected();
        } catch (RequestNotPermitted denied) {
            if (pulse != null) pulse.count(full ? "rest_permit_overflow" : "rest_permit_timeout");
            throw denied;
        } finally {
            if (delayed) {
                long elapsed = System.nanoTime()-started;
                ExecutionSpan.stage("rest_permit",elapsed);
                if (pulse != null) pulse.measure("rest_permit_request",elapsed);
            }
        }
    }

    // A quota-bound read cannot block a different UID or a close, even within the same lane.
    private Ticket head(long now) {
        for (var t : urgent) if (untilAllowed(t.account(),now) == 0) return t;
        for (var t : normal) if (untilAllowed(t.account(),now) == 0) return t;
        return null;
    }

    private long untilAllowed(String account,long now) {
        if (account == null) return 0;
        while (!reads.isEmpty() && now-reads.getFirst().at() >= PERIOD) reads.removeFirst();
        int count = 0;
        for (var it = reads.descendingIterator(); it.hasNext();) {
            var read = it.next();
            if (account.isEmpty() || read.account().isEmpty() || account.equals(read.account())) {
                if (++count == rollingLimit) return PERIOD-(now-read.at());
            }
        }
        return 0;
    }

    private RateLimiter budget(String account) {
        if (scoped == null || account == null || account.isEmpty()) return limiter;
        int slot = Integer.parseInt(account);
        if (scoped[slot] == null)
            scoped[slot] = RateLimiter.of(limiter.getName()+"-verified",limiter.getRateLimiterConfig());
        return scoped[slot];
    }

    private boolean take(String account) {
        if (Thread.currentThread().isInterrupted()) throw rejected();
        var selected = budget(account);
        if (selected.getMetrics().getAvailablePermissions() <= 0 || !selected.acquirePermission()) return false;
        if (account != null) reads.addLast(new Grant(account,System.nanoTime()));
        return true;
    }

    private static long untilRefresh(RateLimiter limiter) {
        if (limiter instanceof AtomicRateLimiter atomic)
            return Math.max(1L,atomic.getDetailedMetrics().getNanosToWait());
        return TimeUnit.MILLISECONDS.toNanos(5);
    }

    private RequestNotPermitted rejected() { return RequestNotPermitted.createRequestNotPermitted(limiter); }
}

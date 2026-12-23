package com.example.quant.crypto.filter;

import com.example.quant.agent.market.OrderBookLiquidityService;
import com.example.quant.agent.market.OrderBookLiquiditySnapshot;
import com.example.quant.agent.scan.ScanContext;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Screens the survivors of the ticker filters before allocating expensive analysis slots. */
public final class OrderBookPrefilter {
    private static final int MAX_CONCURRENT = 4;
    // Reserve order-book capacity for deep analysis and order confirmation.
    private static final int REQUESTS_PER_WINDOW = 24;
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2);
    private final ArrayDeque<Long> requestStarts = new ArrayDeque<>();
    private final OrderBookLiquidityService books;

    public OrderBookPrefilter(OrderBookLiquidityService books) {
        this.books = books;
    }

    public FilterOutcome apply(FilterOutcome input, ScanContext ctx) {
        long started = System.nanoTime();
        try { return filter(input,ctx); }
        finally { if (books != null) books.prefilterCompleted(System.nanoTime()-started); }
    }

    private FilterOutcome filter(FilterOutcome input, ScanContext ctx) {
        var passed = new ArrayList<FilterContext>();
        var rejected = new ArrayList<>(input.rejected());
        var candidates = input.passed();
        int unavailable = 0;
        var observed = new java.util.LinkedHashMap<String, OrderBookLiquiditySnapshot>();
        input.funnel().recordStage("before_order_book", candidates.size());
        if (books != null) books.preparePrefilter(candidates.stream().map(FilterContext::instId).toList());
        if (!candidates.isEmpty()) {
            var snapshots = new OrderBookLiquiditySnapshot[candidates.size()];
            try {
                int incomplete = readBooks(candidates,ctx,snapshots);
                if (incomplete > 0 || ctx.isExpired()) {
                    ctx.addSkippedByDeadline(incomplete);
                    ctx.markPartialTimeout();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                ctx.addSkippedByDeadline(candidates.size());
                ctx.markPartialTimeout();
                java.util.Arrays.fill(snapshots,null);
            }
            for (int i = 0; i < candidates.size(); i++) {
                var candidate = candidates.get(i);
                var book = snapshots[i];
                if (book != null && book.midPrice().signum() > 0) observed.put(candidate.instId(), book);
                if (book != null && book.tradable()) {
                    passed.add(candidate);
                } else {
                    String reason = book == null ? "BOOK_UNAVAILABLE" : book.denyReason();
                    if (book == null || book.midPrice().signum() == 0) unavailable++;
                    rejected.add(new FilterOutcome.RejectedCandidate(candidate,
                            FilterResult.reject("order_book", reason)));
                }
            }
        }
        input.funnel().recordStage("after_order_book", passed.size());
        input.funnel().recordStage("order_book_unavailable", unavailable);
        return new FilterOutcome(passed, rejected, input.funnel(), java.util.Map.copyOf(observed));
    }

    // Market callbacks only publish immutable quotes. The scan thread checks them independently
    // of the four blocking HTTP readers. A pending index is owned by exactly one of those paths.
    private static final long RESCAN_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
    private record Readback(int index,OrderBookLiquiditySnapshot book) {}

    private int readBooks(List<FilterContext> candidates,ScanContext ctx,OrderBookLiquiditySnapshot[] results)
            throws InterruptedException {
        boolean refresh = books != null && books.prefilterCanRefresh();
        var pending = new ArrayDeque<Integer>(candidates.size());
        for (int i=0;i<candidates.size();i++) pending.add(i);
        int capacity = Math.min(MAX_CONCURRENT,candidates.size());
        var pool = new ThreadPoolExecutor(capacity,capacity,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(capacity));
        var done = new ExecutorCompletionService<Readback>(pool,new ArrayBlockingQueue<>(capacity));
        int active = 0;
        long next = System.nanoTime();
        try {
            while (!ctx.isExpired() && (active > 0 || !pending.isEmpty())) {
                // Only repeat the full pass while workers are occupied. A free worker never
                // waits for a new event or skips an unreadable contract. Preserve input order.
                long now = System.nanoTime();
                boolean sweep = refresh && now-next >= 0;
                if (sweep) next = now + RESCAN_NANOS;
                for (int i=pending.size(); i>0 && !ctx.isExpired() && (sweep || active<capacity); i--) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    int index = pending.removeFirst();
                    String id = candidates.get(index).instId();
                    var fast = local(id);
                    if (ctx.isExpired()) {
                        pending.addFirst(index);
                        break;
                    }
                    if (fast != null) {
                        results[index] = fast;
                    } else if (active < capacity) {
                        done.submit(() -> new Readback(index, remote(id,ctx,refresh)));
                        active++;
                    } else {
                        pending.addLast(index);
                    }
                }
                if (active == 0 || ctx.isExpired()) break;
                long wait = ctx.remainingTime().toNanos();
                if (refresh && !pending.isEmpty()) {
                    wait = Math.min(wait,Math.max(0,next-System.nanoTime()));
                }
                var ready = done.poll(wait,TimeUnit.NANOSECONDS);
                while (ready != null && !ctx.isExpired()) {
                    active--;
                    try {
                        var read = ready.get();
                        results[read.index()] = read.book();
                    } catch (ExecutionException ex) {
                        // Unavailable or rejected lookup. Keep the matching result empty.
                    }
                    ready = done.poll();
                }
            }
            return active + pending.size();
        } finally {
            pool.shutdownNow();
        }
    }

    private OrderBookLiquiditySnapshot local(String id) {
        try { return books == null ? null : books.prefilter(id); }
        catch (RuntimeException unavailable) { return null; }
    }

    private OrderBookLiquiditySnapshot remote(String id,ScanContext ctx,boolean refresh) throws InterruptedException {
        if (books == null || ctx.isExpired()) return null;
        long delay;
        while ((delay = reserveOrDelay()) > 0) {
            // No permit was consumed. An exchange update can satisfy the request during
            // the existing wait. Never hold the rate-window lock during a read or sleep.
            TimeUnit.NANOSECONDS.sleep(refresh ? Math.min(delay,RESCAN_NANOS) : delay);
            if (ctx.isExpired()) return null;
            if (refresh) {
                var quote = local(id);
                if (quote != null) return quote;
            }
        }
        if (Thread.interrupted()) throw new InterruptedException();
        if (ctx.isExpired()) return null;
        books.prefilterRest();
        return books.snapshot(id,ctx.requestTimeout());
    }

    private synchronized long reserveOrDelay() {
        long now = System.nanoTime();
        while (!requestStarts.isEmpty() && now - requestStarts.getFirst() >= WINDOW_NANOS) {
            requestStarts.removeFirst();
        }
        if (requestStarts.size() >= REQUESTS_PER_WINDOW) return WINDOW_NANOS - (now - requestStarts.getFirst());
        requestStarts.addLast(now);
        return 0;
    }
}

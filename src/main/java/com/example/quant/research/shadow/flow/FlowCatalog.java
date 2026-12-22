package com.example.quant.research.shadow.flow;

import com.example.quant.crypto.scout.MarketScout;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** One catalogue writer, lock-free immutable plans for the socket and the read side. */
final class FlowCatalog {
    static final int SLOTS = 24;
    static final int ROTATE_SECONDS = 60;
    private static final Pattern SWAP = Pattern.compile("[\\p{L}\\p{M}\\p{N}_.]{1,40}-USDT-SWAP");
    private final String venue;
    private volatile Plan plan = new Plan(null, null, Set.of(), Set.of(), "UNAVAILABLE");
    private String cursor;
    private Instant rotateAt;

    record Plan(Instant effectiveAt, Instant sourceAt, Set<String> symbols, Set<String> active, String status) {
        boolean fresh(Instant now) {
            return sourceAt != null && !now.isBefore(effectiveAt) && !sourceAt.isBefore(now.minusSeconds(300));
        }
    }

    FlowCatalog(String venue) {
        this.venue = venue;
    }

    Plan plan() { return plan; }

    Plan update(MarketScout.Frame frame, Instant now) {
        if (frame == null || !venue.equals(frame.venue()) || frame.signals() == null
                || frame.at() == null || frame.at().isAfter(now)
                || plan.sourceAt() != null && frame.at().isBefore(plan.sourceAt())) {
            if (plan.sourceAt() != null && !plan.fresh(now))
                plan = new Plan(now, plan.sourceAt(), plan.symbols(), Set.of(), "STALE");
            return plan;
        }
        var universe = new TreeSet<String>();
        for (var row : frame.signals()) {
            if (row != null && row.symbol() != null && SWAP.matcher(row.symbol()).matches()) universe.add(row.symbol());
        }
        var all = Set.copyOf(universe);
        if (frame.at().isBefore(now.minusSeconds(300)))
            return plan = new Plan(now, frame.at(), all, Set.of(), "STALE");
        if (all.isEmpty()) return plan = new Plan(now, frame.at(), all, Set.of(), "UNAVAILABLE");

        var selected = new LinkedHashSet<String>();
        if (rotateAt != null && now.isBefore(rotateAt) && !plan.active().isEmpty()) {
            // Hold each selection longer than the 31s required for the first non-overlapping Z score.
            selected.addAll(plan.active());
            selected.retainAll(all);
        } else {
            for (String symbol : List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP"))
                if (universe.contains(symbol)) selected.add(symbol);
            frame.signals().stream()
                    .filter(r -> r != null && r.symbol() != null && universe.contains(r.symbol()))
                    .filter(r -> r.rejection() == null && r.rank() != null && !selected.contains(r.symbol()))
                    .filter(r -> "CANDIDATE".equals(r.stage()) || "RESERVE".equals(r.stage()))
                    .sorted(Comparator.comparing(MarketScout.Signal::rank).thenComparing(MarketScout.Signal::symbol))
                    .map(MarketScout.Signal::symbol).distinct().limit(6).forEach(selected::add);
            rotateAt = now.plusSeconds(ROTATE_SECONDS);
        }
        // Cursor over the stable instrument ordering, independent of changing scores and scan ordering.
        universe.removeAll(selected);
        while (!universe.isEmpty() && selected.size() < SLOTS) {
            var next = cursor == null ? null : universe.higher(cursor);
            cursor = next == null ? universe.first() : next;
            selected.add(cursor);
            universe.remove(cursor);
        }
        return plan = new Plan(now, frame.at(), all, Set.copyOf(selected), "OK");
    }
}

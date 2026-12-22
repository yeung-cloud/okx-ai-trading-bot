package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/** Bounded per-venue timeline. Publish and rotate only on the research socket worker. */
final class FlowHistory {
    static final int RETENTION_SECONDS = 120;
    private final ConcurrentHashMap<String, Timeline> history = new ConcurrentHashMap<>();

    void publish(FlowSnapshot snapshot) {
        history.computeIfAbsent(snapshot.symbol(), k -> new Timeline()).put(snapshot);
    }

    FlowSnapshot before(String symbol, Instant cutoff) {
        var timeline = history.get(symbol);
        return timeline == null ? null : timeline.before(cutoff);
    }

    void expire(Instant now) {
        Instant oldest = now.minusSeconds(RETENTION_SECONDS + 2);
        history.values().removeIf(t -> t.expire(oldest));
    }

    private static final class Timeline {
        private final TreeMap<Instant, FlowSnapshot> points = new TreeMap<>();

        synchronized void put(FlowSnapshot value) {
            if (!points.isEmpty() && value.asOf().isBefore(points.lastKey())) return;
            points.put(value.asOf(), value);
            while (points.size() > 2 * RETENTION_SECONDS + 8) points.pollFirstEntry();
        }

        synchronized FlowSnapshot before(Instant cutoff) {
            var point = points.floorEntry(cutoff);
            return point == null ? null : point.getValue();
        }

        synchronized boolean expire(Instant oldest) {
            while (!points.isEmpty() && points.firstKey().isBefore(oldest)) points.pollFirstEntry();
            return points.isEmpty();
        }
    }
}

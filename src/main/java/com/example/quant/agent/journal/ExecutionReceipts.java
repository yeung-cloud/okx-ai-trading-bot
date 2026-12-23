package com.example.quant.agent.journal;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.latency.ExecutionTelemetry.Trace;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Join immutable local spans to actual exchange executions. Unknown clock or quantity stays unknown. */
public final class ExecutionReceipts {
    private ExecutionReceipts() {}

    private static boolean observed(Trace t) {
        return ("DEMO".equals(t.venue()) || "LIVE".equals(t.venue())) && t.venue().equals(t.source());
    }

    // Repeated notifications and separate exit legs do not establish multiple entries.
    // Absence of receipt evidence stays unknown, even when the local intent was authorized.
    public static OptionalLong duplicateOrders(List<Trace> traces, List<Event> entries) {
        var orders = new HashMap<String,Set<String>>();
        var sent = new HashSet<List<String>>();
        for (var t : traces) {
            if (t.symbol() != null && t.decisionId() != null && t.timestamps().containsKey("orderSubmittedAt")
                    && observed(t)) sent.add(List.of(t.decisionId(), t.symbol()));
        }
        for (var e : entries) {
            if (e.symbol() == null || e.decisionId() == null || !sent.contains(List.of(e.decisionId(), e.symbol()))) continue;
            String id = entryOrderId(e);
            if (id != null) orders.computeIfAbsent(e.decisionId(), ignored -> new HashSet<>()).add(id);
        }
        return orders.isEmpty() ? OptionalLong.empty()
                : OptionalLong.of(orders.values().stream().mapToLong(ids -> ids.size() - 1L).sum());
    }

    private static String entryOrderId(Event e) {
        if (e.facts() == null || !("ACK".equals(e.stage()) || "FILL".equals(e.stage())
                && "ENTRY".equalsIgnoreCase(e.facts().path("level").asText()))) return null;
        String id = e.facts().path("exchangeOrderId").asText("");
        return id.isBlank() ? null : id;
    }

    public static Trace attach(Trace t, List<Event> entries) {
        if (entries == null || entries.isEmpty() || !t.timestamps().containsKey("orderSubmittedAt")
                || !observed(t)) return t;
        var events = entries.stream().filter(e -> t.decisionId().equals(e.decisionId())
                && e.symbol() != null && e.symbol().equals(t.symbol()) && e.facts() != null).toList();
        var withdrawn = new HashSet<String>();
        for (var e : events) {
            var attempt = e.facts().path("attempt").asText("");
            if ("REJECTED".equals(e.stage()) && !attempt.isBlank() && e.facts().path("sent").isBoolean()
                    && !e.facts().path("sent").booleanValue()) withdrawn.add(attempt);
        }
        var approvals = events.stream().filter(e -> "AUTHORIZED".equals(e.stage())
                && !withdrawn.contains(e.facts().path("attempt").asText(""))).toList();
        if (events.stream().map(ExecutionReceipts::entryOrderId).filter(Objects::nonNull).distinct().limit(2).count() > 1)
            return t;
        if (approvals.size() != 1) return t;
        var order = approvals.get(0).facts().path("submittedOrder");
        if (!t.decisionId().equals(order.path("clOrdId").asText())) return t;
        var fills = events.stream().filter(e -> "FILL".equals(e.stage())
                && "ENTRY".equalsIgnoreCase(e.facts().path("level").asText())).toList();
        if (fills.isEmpty()) return t;
        try {
            var requested = new BigDecimal(order.path("sz").asText());
            if (requested.signum() <= 0) return t;
            var ids = new HashSet<String>();
            var times = new TreeSet<Instant>();
            for (var fill : fills) {
                String trade = fill.facts().path("exchangeTradeId").asText("");
                if (trade.isBlank() || !ids.add(trade) || fill.price() == null || fill.price().signum() <= 0
                        || fill.facts().path("exchangeOrderId").asText("").isBlank()
                        || new BigDecimal(fill.facts().path("size").asText()).signum() <= 0
                        || !order.path("side").asText().equalsIgnoreCase(fill.facts().path("side").asText())) return t;
                times.add(Instant.parse(fill.facts().path("executedAt").asText()));
            }
            var groups = DecisionReview.executions(fills);
            if (groups.size() != 1 || groups.get(0).size().compareTo(requested) > 0) return t;
            var execution = groups.get(0);
            var timestamps = new LinkedHashMap<>(t.timestamps());
            var stages = new LinkedHashMap<>(t.stages());
            timestamps.put("firstFillAt",times.first());
            measure(t,stages,"first_fill",times.first());
            Double actual = null;
            if (execution.size().compareTo(requested)==0) {
                timestamps.put("finalFillAt",times.last());
                measure(t,stages,"final_fill",times.last());
                if (execution.adverseBps()!=null) actual = execution.adverseBps().doubleValue();
            }
            return new Trace(t.signalId(),t.decisionId(),t.agentId(),t.symbol(),t.venue(),t.cause(),t.status(),
                    t.reason(),t.source(),Map.copyOf(stages),Map.copyOf(timestamps),t.expectedBps(),actual,
                    t.clockOffsetMs(),t.clockUncertaintyMs());
        } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException invalid) {
            return t;
        }
    }

    private static void measure(Trace t, Map<String,Double> stages, String phase, Instant exchangeTime) {
        if (t.clockOffsetMs() == null || t.clockUncertaintyMs() == null || t.clockUncertaintyMs() < 0) return;
        Instant atExchange = t.timestamps().get("orderSubmittedAt").plusMillis(t.clockOffsetMs());
        double elapsed = Duration.between(atExchange,exchangeTime).toNanos()/1_000_000.0;
        if (elapsed > t.clockUncertaintyMs()) stages.put(phase,elapsed);
    }
}

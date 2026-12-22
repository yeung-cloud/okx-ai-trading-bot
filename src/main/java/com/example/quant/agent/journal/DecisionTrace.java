package com.example.quant.agent.journal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Correlation only. Never use this scope to choose an owner, account, direction or risk limit. */
public final class DecisionTrace implements AutoCloseable {
    private static final ThreadLocal<DecisionTrace> CURRENT = new ThreadLocal<>();
    private final DecisionTrace previous;
    private final Long agent;
    private final String scan;
    private final java.util.ArrayList<Runnable> deferred = new java.util.ArrayList<>();
    private String pendingId;
    private String id = UUID.randomUUID().toString();
    private Map<String, ?> signal = Map.of();

    private DecisionTrace(String scan, Long agent) {
        previous = CURRENT.get();
        this.scan = scan;
        this.agent = agent;
    }

    public static DecisionTrace begin(String scan, Long agent) {
        var trace = new DecisionTrace(scan, agent);
        CURRENT.set(trace);
        return trace;
    }

    public static DecisionTrace current() { return CURRENT.get(); }
    public String id() { return id; }
    public Long agent() { return agent; }
    public String scan() { return scan; }
    public Map<String, ?> signal() { return signal; }

    public static void link(String order) {
        var trace = CURRENT.get();
        if (trace != null && order != null && !order.isBlank()) trace.id = order;
        com.example.quant.latency.ExecutionSpan.link(order);
    }

    public static void linkPending(String clientId, String pendingId) {
        var trace = CURRENT.get();
        if (trace != null) {
            link(clientId);
            trace.pendingId = pendingId;
        }
    }

    public String pendingId() { return pendingId; }

    public static void signal(Map<String, ?> facts) {
        var trace = CURRENT.get();
        if (trace != null) trace.signal = new LinkedHashMap<>(facts);
    }

    public static void candidate(com.example.quant.crypto.dto.ContractCandidate candidate) {
        var trace = CURRENT.get();
        if (trace == null || candidate == null) return;
        trace.id = UUID.randomUUID().toString();
        trace.pendingId = null;
        com.example.quant.latency.ExecutionSpan.signal(trace.id,candidate.instId(),java.time.Instant.now(),
                null,candidate.estimatedSlippageBps() == null ? null : candidate.estimatedSlippageBps().doubleValue());
        com.example.quant.latency.ExecutionSpan.evaluated();
        signal(com.example.quant.latency.ExecutionSpan.measured("strategy", () -> facts(candidate)));
    }

    public static Map<String,Object> facts(com.example.quant.crypto.dto.ContractCandidate candidate) {
        // Candidates are built before the scanner closes its public frame. Only the later
        // selection can use that frame. Never replace this cutoff with the async writer clock.
        return facts(candidate,java.time.Instant.now());
    }

    static Map<String,Object> facts(com.example.quant.crypto.dto.ContractCandidate candidate,java.time.Instant selected) {
        var scores = com.example.quant.crypto.selection.ProgramDirectionScores.evaluate(candidate, selected);
        var direction = candidate.trendDirection() == com.example.quant.market.DirectionBias.BULLISH ? "LONG"
                : candidate.trendDirection() == com.example.quant.market.DirectionBias.BEARISH ? "SHORT" : "NONE";
        return DecisionJournal.fields("symbol", candidate.instId(), "at", selected, "candidateAt", candidate.createdAt(),
                "regime", scores.regime(), "longScore", scores.longScore(), "shortScore", scores.shortScore(),
                "preferred", scores.preferredSide(), "factors", scores.factors(),
                "candidate", direction, "price", candidate.entryPrice(), "stop", candidate.stopLossPrice(),
                "target", candidate.takeProfitPrice(), "score", candidate.score(), "rank", candidate.finalRankScore(),
                "spreadBps", candidate.spreadBps(), "action", candidate.action(), "signalType", candidate.signalType());
    }

    /** Rejects are written when this decision releases its execution path, with their original observation time. */
    static void afterDecision(Runnable record) {
        var trace = CURRENT.get();
        if (trace == null || trace.deferred.size() >= 256) record.run();
        else trace.deferred.add(record);
    }

    @Override public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
        deferred.forEach(Runnable::run);
        deferred.clear();
    }
}

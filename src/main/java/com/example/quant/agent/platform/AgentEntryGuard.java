package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import java.util.function.Supplier;

/** A queued multi-symbol decision is valid only for the exact agent revision the operator authorized. */
public record AgentEntryGuard(Long id, String owner, long revision, TradingAgentStatus status, boolean manual,
                              java.util.List<Long> binding, java.util.function.BooleanSupplier stopped,
                              TradingAgentRunMode mode, int maximum, Capacity capacity) {
    @FunctionalInterface interface Capacity {
        void require(String owner, String symbol, int maximum, String exclude,
                     java.util.List<com.example.quant.account.dto.PositionSummary> positions);
    }
    public AgentEntryGuard { if (binding != null) binding = java.util.List.copyOf(binding); }
    private static final ThreadLocal<AgentEntryGuard> ACTIVE = new ThreadLocal<>();

    static AgentEntryGuard capture(TradingAgentEntity agent, boolean manual) {
        return new AgentEntryGuard(agent.getId(), agent.getUserName(), agent.getRevision(), agent.getStatus(), manual,
                null, () -> false,agent.getRunMode(),Math.max(1,agent.getMaxOpenPositions()),null);
    }

    AgentEntryGuard queued(java.util.List<Long> binding, MultiAgentDispatch dispatcher) {
        return new AgentEntryGuard(id,owner,revision,status,manual,binding,dispatcher::closed,mode,maximum,capacity);
    }

    AgentEntryGuard withCapacity(Capacity check) {
        return new AgentEntryGuard(id,owner,revision,status,manual,binding,stopped,mode,maximum,check);
    }

    static void requireCapacity(String symbol,String exclude,
                                java.util.List<com.example.quant.account.dto.PositionSummary> positions) {
        var claim=ACTIVE.get();
        if (claim!=null && claim.capacity!=null)
            claim.capacity.require(claim.owner,symbol,claim.maximum,exclude,positions);
    }

    boolean revisionMatches(TradingAgentRepository agents) {
        return (mode == TradingAgentRunMode.MANUAL_CONFIRM
                ? agents.manualExecutionRevision(id,owner,status)
                : agents.executionRevision(id,owner,status)).filter(v -> v==revision).isPresent();
    }

    public static Long currentAgentId() {
        var claim = ACTIVE.get();
        return claim == null ? null : claim.id();
    }

    /** Compare the already-required final binding read with the pre-queue version. */
    public static boolean matchesBinding(String owner,java.util.List<Long> active) {
        var claim = ACTIVE.get();
        return claim == null || claim.owner.equals(owner) && (claim.binding == null
                || claim.binding.size()==1 && claim.binding.equals(active));
    }

    <T> T execute(TradingAgentRepository agents, Supplier<T> work) {
        if (ACTIVE.get() != null) throw new IllegalStateException("AGENT_ENTRY_ALREADY_ACTIVE");
        return AuthUserContext.withBoundOkxAccount(owner, () -> {
            ACTIVE.set(this);
            try {
                requireUnchanged(agents);
                return work.get();
            } finally {
                ACTIVE.remove();
            }
        });
    }

    static void requireUnchanged(TradingAgentRepository agents) {
        var claim = ACTIVE.get();
        if (claim == null) return; // Non-agent calls and fixed-symbol intents have separate authorization paths.
        boolean eligible = claim.status == TradingAgentStatus.RUNNING
                || claim.manual && claim.status == TradingAgentStatus.PAUSED;
        if (!eligible || claim.stopped.getAsBoolean() || !AuthUserContext.requiresBoundOkxAccount()
                || AuthUserContext.currentUsername().filter(claim.owner::equals).isEmpty()
                || !claim.revisionMatches(agents))
            throw new IllegalStateException("AGENT_AUTHORIZATION_CHANGED");
    }
}

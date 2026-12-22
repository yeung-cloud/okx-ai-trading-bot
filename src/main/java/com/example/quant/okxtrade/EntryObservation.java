package com.example.quant.okxtrade;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.latency.ExecutionPulse;
import java.time.Clock;
import java.time.Instant;

/** Synchronous confirmation scope. Fresh REST observations never revive a superseded decision. */
public final class EntryObservation implements AutoCloseable {
    private static final ThreadLocal<EntryObservation> ACTIVE = new ThreadLocal<>();
    private final ExecutionPulse events;
    private final String owner;
    private final String symbol;
    private final long accountVersion;
    private final long marketVersion;
    private final Instant expiresAt;
    private final Clock clock;
    private final Runnable additionalCheck;

    public EntryObservation(ExecutionPulse events, String symbol, Instant expiresAt, Clock clock) {
        this(events, symbol, expiresAt, clock, null);
    }

    /** Short-lived scope across the actual leverage POST and each explicitly rejected retry. */
    public static EntryObservation beforeFixedLeverage(String symbol, Runnable check) {
        return new EntryObservation(null, symbol, null, null, java.util.Objects.requireNonNull(check));
    }

    private EntryObservation(ExecutionPulse events, String symbol, Instant expiresAt, Clock clock, Runnable check) {
        if (ACTIVE.get() != null) throw new IllegalStateException("NESTED_ENTRY_OBSERVATION");
        this.additionalCheck = check;
        this.events = events;
        this.symbol = symbol;
        this.owner = currentOwner();
        this.accountVersion = events == null ? 0 : events.accountVersion(owner);
        this.marketVersion = events == null ? 0 : events.marketVersion(symbol);
        this.expiresAt = expiresAt;
        this.clock = clock;
        ACTIVE.set(this);
    }

    private static String currentOwner() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    public static void requireCurrent(String instId) {
        EntryObservation prior = ACTIVE.get();
        if (prior == null) return; // Fixed-symbol trades carry a dedicated signal window.
        if (!prior.owner.equals(currentOwner()) || !prior.symbol.equals(instId))
            throw new OrderNotSubmittedException("ENTRY_SCOPE_CHANGED",null);
        if (prior.expiresAt != null && !prior.clock.instant().isBefore(prior.expiresAt))
            throw new OrderNotSubmittedException("ENTRY_SIGNAL_EXPIRED",null);
        if (prior.additionalCheck != null) prior.additionalCheck.run();
        if (prior.events == null) return;
        if (!prior.events.trusted(instId) || prior.events.marketVersion(instId) != prior.marketVersion)
            throw new OrderNotSubmittedException("MARKET_UNTRUSTED",null);
        if (prior.events.accountVersion(prior.owner) != prior.accountVersion)
            throw new OrderNotSubmittedException("ENTRY_ACCOUNT_CHANGED",null);
    }

    @Override public void close() { ACTIVE.remove(); }
}

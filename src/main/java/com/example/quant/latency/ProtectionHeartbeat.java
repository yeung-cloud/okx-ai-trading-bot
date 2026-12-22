package com.example.quant.latency;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.config.AgentProperties;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Diagnostic liveness only. The DB protection status must independently confirm the actual orders.
 * Fixed positions have a two-second fallback. Ordinary recovery has a configurable cadence.
 */
@Component
public final class ProtectionHeartbeat {
    private static final long FIXED_MAX_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int LIMIT = 4096;
    private record Key(String owner, String mode, Long fixedTrade) {}
    private final LinkedHashMap<Key,Long> last = new LinkedHashMap<>();
    private final long recoveryMaxNanos;
    private final LongSupplier clock;

    @Autowired
    public ProtectionHeartbeat(AgentProperties config) {
        this(config.recovery().intervalSeconds(),System::nanoTime);
    }

    ProtectionHeartbeat(int intervalSeconds, LongSupplier clock) {
        this.clock = clock;
        recoveryMaxNanos = TimeUnit.SECONDS.toNanos(2L * Math.max(1,intervalSeconds) + 10);
    }

    public void fixed(String owner,String mode,Long trade) {
        if (trade != null) mark(new Key(owner,mode,trade));
    }

    public void ordinary(String owner,String mode) { mark(new Key(owner,mode,null)); }

    private synchronized void mark(Key key) {
        if (key.owner() == null || key.mode() == null) return;
        last.remove(key);
        last.put(key,clock.getAsLong());
        if (last.size() > LIMIT) last.remove(last.keySet().iterator().next());
    }

    @EventListener
    synchronized void reset(OkxAccountBoundEvent event) { clear(event.username()); }
    @EventListener
    synchronized void reset(OkxAccountUnboundEvent event) { clear(event.username()); }

    private void clear(String owner) { last.keySet().removeIf(k -> k.owner().equals(owner)); }

    public synchronized String status(String owner,String mode,List<Long> fixed,boolean ordinary) {
        if (fixed.isEmpty() && !ordinary) return "READY";
        long now = clock.getAsLong();
        boolean unknown = false;
        for (Long id : fixed) {
            Long previous = id == null ? null : last.get(new Key(owner,mode,id));
            if (previous == null) unknown = true;
            else if (now-previous > FIXED_MAX_NANOS) return "STALE";
        }
        if (ordinary) {
            Long previous = last.get(new Key(owner,mode,null));
            if (previous == null) unknown = true;
            else if (now-previous > recoveryMaxNanos) return "STALE";
        }
        return unknown ? "UNKNOWN" : "ACTIVE";
    }
}

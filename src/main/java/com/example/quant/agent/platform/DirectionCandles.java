package com.example.quant.agent.platform;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.latency.ExecutionPulse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import com.example.quant.crypto.dto.ContractCandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class DirectionCandles {
    private static final Logger log = LoggerFactory.getLogger(DirectionCandles.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Map<String, Frame> FRAMES = Map.of(
            "1m", new Frame(60, 15),
            "5m", new Frame(300, 45),
            "15m", new Frame(900, 120),
            "1H", new Frame(3600, 300),
            "4H", new Frame(14400, 600));

    private record Frame(int seconds, int ttl) {
        long lastOpen(Instant now) {
            return Math.floorDiv(now.getEpochSecond(), seconds) * seconds - seconds;
        }
    }
    static final int LIMIT = 1024;
    record Instrument(String venue, String owner, boolean bound, Long binding, String symbol) {
        @Override public String toString() { return symbol; }
    }
    record Key(Instrument instrument, String bar) {}
    private record Entry(String exchange, String source, Instant fetchedAt, Instant receivedAt,
                         Instant updatedAt, long version, long marketEpoch, long lastOpen,
                         Instant expiresAt, List<ContractCandle> candles) {
        boolean usable(Instant now, long end, long epoch) {
            return epoch == marketEpoch && lastOpen == end && !now.isBefore(fetchedAt) && now.isBefore(expiresAt);
        }
    }
    private static final class Slot {
        volatile Entry active;
        volatile Entry prepared;
    }

    private final OkxMarketService market;
    private final String venue;
    private final ExecutionPulse pulse;
    private final AtomicLong version = new AtomicLong();
    private final Map<Key, Slot> cache = new LinkedHashMap<>(64,0.75f,true);
    private final Map<String, Long> bindings = new LinkedHashMap<>(32,0.75f,true);

    public DirectionCandles(OkxMarketService market) {
        this(market, null, new ExecutionPulse());
    }

    @Autowired
    DirectionCandles(OkxMarketService market, TradingProperties trading, ExecutionPulse pulse) {
        this.market = market;
        this.venue = trading == null ? "DISABLED" : trading.mode().name();
        this.pulse = pulse;
    }

    // Only directory access runs under a shared monitor. The credential revision comes
    // from the already verified task. It grants no authorization to read private endpoints.
    synchronized void binding(String owner, Long revision) {
        if (revision == null) bindings.remove(owner);
        else {
            bindings.put(owner,revision);
            if (bindings.size() > LIMIT) bindings.remove(bindings.keySet().iterator().next());
        }
    }

    @EventListener
    synchronized void rebound(OkxAccountBoundEvent event) {
        bindings.remove(event.username());
        cache.keySet().removeIf(k -> event.username().equals(k.instrument().owner()));
    }

    synchronized Instrument instrument(String symbol) {
        String owner = AuthUserContext.currentUsername().orElse("");
        boolean bound = AuthUserContext.requiresBoundOkxAccount();
        return new Instrument(venue,owner,bound,bound ? bindings.get(owner) : null,symbol);
    }

    private synchronized Slot slot(Key key) {
        var slot = cache.get(key);
        if (slot == null) {
            slot = new Slot();
            cache.put(key,slot);
            if (cache.size() > LIMIT) cache.remove(cache.keySet().iterator().next());
        }
        return slot;
    }

    private synchronized Slot known(Key key) { return cache.get(key); }

    public List<ContractCandle> get(String symbol, String bar, Instant now) {
        if (symbol == null || symbol.isBlank() || bar == null || now == null) return List.of();
        Frame frame = FRAMES.get(bar);
        if (frame == null) return List.of();
        long lastOpen = frame.lastOpen(now);
        var key = new Key(instrument(symbol),bar);
        Slot slot = slot(key);
        // A cache miss may serialize callers of this exact series only. Never wait on a
        // background refresh, an unrelated key or a hash bin containing another symbol.
        synchronized (slot) {
            long epoch = pulse.marketVersion(symbol);
            Entry active = slot.active;
            if (active != null && active.usable(now,lastOpen,epoch)) return active.candles();
            Entry ready = slot.prepared;
            if (ready != null && ready.usable(now,lastOpen,epoch) && !ready.receivedAt().isAfter(now)
                    && !ready.updatedAt().isAfter(now) && (active == null || active.version() < ready.version())
                    && pulse.trusted(symbol)) {
                slot.active = ready;
                pulse.countFor(key.instrument().owner(),"direction_hit");
                return ready.candles();
            }
            pulse.countFor(key.instrument().owner(),"direction_fetch");
            long request = version.incrementAndGet();
            List<ContractCandle> series;
            long started = System.nanoTime();
            try {
                series = closedHistory(market.candles(symbol, bar, 120, TIMEOUT),lastOpen,frame.seconds());
            } catch (RuntimeException ex) {
                log.debug("Direction candles unavailable for {} {}", symbol, bar, ex);
                series = List.of();
            } finally {
                pulse.measureFor(key.instrument().owner(),"direction_read",System.nanoTime()-started);
            }
            var received = Instant.now();
            if (active == null || !active.fetchedAt().isAfter(now)) {
                slot.active = new Entry("OKX","REST_CANDLES",now,received,Instant.now(),request,epoch,lastOpen,
                        now.plusSeconds(series.isEmpty() ? 10 : frame.ttl()),series);
            }
            return series;
        }
    }

    Instrument forRoute(SingleSymbolEventDispatch.Route route, String symbol) {
        boolean bound = route.mode() == TradingAgentRunMode.AUTO;
        return new Instrument(venue,route.owner(),bound,bound ? route.binding() : null,symbol);
    }

    boolean prepare(Key key, java.util.function.Supplier<Instant> clock) {
        String symbol = key.instrument().symbol();
        Frame frame = FRAMES.get(key.bar());
        if (frame == null || !pulse.trusted(symbol)) return false;
        long epoch = pulse.marketVersion(symbol);
        Instant start = clock.get();
        long lastOpen = frame.lastOpen(start);
        Instant end = Instant.ofEpochSecond(lastOpen + frame.seconds());
        // Never carry a refresh over a bucket close. Leave the original direct read
        // in charge if the response crosses the boundary or is still in flight.
        if (!start.plusSeconds(2).isBefore(end.plusSeconds(frame.seconds()))) return false;
        var slot = slot(key);
        var active = slot.active;
        var prepared = slot.prepared;
        if (active != null && active.usable(start.plusSeconds(4),lastOpen,epoch)
                || prepared != null && prepared.usable(start.plusSeconds(4),lastOpen,epoch)) return false;
        long request = version.incrementAndGet();
        String owner = key.instrument().owner();
        try {
            var fetched = market.prepareDirection(symbol,key.bar(),frame.seconds(),end,TIMEOUT);
            Instant received = clock.get();
            var series = closedHistory(fetched,lastOpen,frame.seconds());
            Instant updated = clock.get();
            Instant expires = start.plusSeconds(frame.ttl());
            if (series.size() != 119 || received.isBefore(start) || updated.isBefore(received)
                    || frame.lastOpen(updated) != lastOpen || !updated.isBefore(expires)
                    || !pulse.trusted(symbol) || pulse.marketVersion(symbol) != epoch) {
                pulse.countFor(owner,"direction_unverified");
            } else {
                slot.prepared = new Entry("OKX","REST_CANDLES",updated,received,updated,request,epoch,
                        lastOpen,expires,series);
                pulse.countFor(owner,"direction_prepared");
            }
        } catch (RuntimeException unavailable) {
            pulse.countFor(owner,"direction_unavailable");
        }
        return true;
    }

    // Protection and rule lookups see only the series activated by a decision. In particular
    // background work cannot change an already active reversal or take-profit condition.
    List<ContractCandle> cached(String symbol, String bar, Instant now) {
        if (symbol == null || bar == null || now == null) return List.of();
        Frame frame = FRAMES.get(bar);
        if (frame == null) return List.of();
        var slot = known(new Key(instrument(symbol),bar));
        Entry entry = slot == null ? null : slot.active;
        return entry != null && entry.lastOpen() == frame.lastOpen(now) && !entry.fetchedAt().isAfter(now)
                ? entry.candles() : List.of();
    }

    // Every window used by the analyzer ends at the latest closed candle and has no gaps.
    private static List<ContractCandle> closedHistory(List<ContractCandle> candles, long lastOpen, int step) {
        if (candles == null) return List.of();
        TreeMap<Long, ContractCandle> byOpen = new TreeMap<>();
        for (ContractCandle c : candles) {
            if (c == null || c.timestamp() == null || !valid(c)) continue;
            long t = c.timestamp().getEpochSecond();
            if (c.timestamp().getNano() == 0 && t <= lastOpen && t % step == 0) byOpen.put(t, c);
        }
        ArrayDeque<ContractCandle> series = new ArrayDeque<>();
        for (long t = lastOpen; byOpen.containsKey(t); t -= step) series.addFirst(byOpen.get(t));
        return List.copyOf(series);
    }

    static boolean valid(ContractCandle c) {
        if (!positive(c.open()) || !positive(c.close()) || !positive(c.low()) || !positive(c.high())
                || c.volume() == null || c.volume().signum() < 0 || !Double.isFinite(c.volume().doubleValue())) return false;
        return c.high().compareTo(c.open().max(c.close())) >= 0 && c.low().compareTo(c.open().min(c.close())) <= 0;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.doubleValue() > 0 && Double.isFinite(value.doubleValue());
    }
}

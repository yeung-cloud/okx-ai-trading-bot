package com.example.quant.realtime.live;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.latency.ExecutionPulse;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Owner-scoped observations, never a proof of available funds, position ownership or flatness.
 * A successful REST check acknowledges one version, it does not fill in missing WS rows.
 */
@Component
public final class PrivateAccountSnapshots {
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final int MAX_ROWS = 2048;
    private static final Set<String> TERMINAL = Set.of("filled", "canceled", "mmp_canceled", "rejected");
    private static final Set<String> DECIMALS = Set.of("availBal","availEq","cashBal","eq","frozenBal","pos",
            "avgPx","availPos","lever","margin","sz","accFillSz","px","fillSz","fillPx");
    private record Account(String owner, TradingMode mode) {}
    public record Fact(Instant observedAt, Instant receivedAt, Map<String,String> fields) {}
    public record Snapshot(String source, String venue, String owner, TradingMode mode, long generation, long version,
                           Instant observedAt, Instant receivedAt, Instant updatedAt, Duration ttl, String status,
                           boolean reconciliationRequired, Map<String,Fact> orders, Map<String,Fact> fills,
                           Map<String,Fact> positions, Map<String,Fact> balances) {}
    public record Delta(boolean changed, boolean incomplete, List<JsonNode> orders) {}

    private final ExecutionPulse pulse;
    private final AtomicLong generations = new AtomicLong();
    private final Map<Account,Feed> current = new ConcurrentHashMap<>();

    public PrivateAccountSnapshots(ExecutionPulse pulse) { this.pulse = pulse; }

    @org.springframework.context.event.EventListener
    public void rebound(com.example.quant.account.OkxAccountBoundEvent event) { bindingChanged(event.username()); }

    @org.springframework.context.event.EventListener
    public void unbound(com.example.quant.account.OkxAccountUnboundEvent event) { bindingChanged(event.username()); }

    private void bindingChanged(String owner) {
        if (owner == null || owner.isBlank()) return;
        // Removing the exact feed fences its callbacks. RESYNC advances the account epoch itself.
        for (var feed : current.values()) {
            if (feed.key.owner().equals(owner)) {
                synchronized (feed) { current.remove(feed.key,feed); }
            }
        }
        AuthUserContext.runAs(owner,() -> pulse.account(owner,null,"RESYNC",null,Instant.now()));
    }

    public Optional<Snapshot> snapshot(String owner, TradingMode mode) {
        if (owner == null || mode == null || AuthUserContext.currentUsername().filter(owner::equals).isEmpty())
            return Optional.empty();
        Feed feed = current.get(new Account(owner,mode));
        return feed == null ? Optional.empty() : Optional.ofNullable(feed.snapshot());
    }

    public Feed begin(String owner, TradingMode mode, Clock clock) {
        if (owner == null || owner.isBlank() || !mode.writesEnabled()) throw new IllegalArgumentException("Account required");
        var key = new Account(owner,mode);
        return current.compute(key,(ignored, previous) -> {
            // A live feed can be replaced without an onClose. A reported gap has already
            // invalidated its approvals, so reconnect must not revoke a fresh REST check.
            if (previous != null && !previous.disconnected) pulse.invalidateAccount(owner);
            return new Feed(key,clock,generations.incrementAndGet());
        });
    }

    public final class Feed {
        private final Account key;
        private final Clock clock;
        private final long generation;
        private final Map<String,Fact> orders = new LinkedHashMap<>();
        private final Map<String,Fact> fills = new LinkedHashMap<>();
        private final Map<String,Fact> positions = new LinkedHashMap<>();
        private final Map<String,Fact> balances = new LinkedHashMap<>();
        private Instant observedAt;
        private Instant receivedAt;
        private Instant updatedAt;
        private long version;
        private String status = "INITIALIZING";
        private boolean resyncRequested;
        private volatile boolean disconnected;

        private Feed(Account key, Clock clock, long generation) {
            this.key = key;
            this.clock = clock;
            this.generation = generation;
            updatedAt = clock.instant();
        }

        public boolean active() { return !disconnected && current.get(key) == this; }
        public synchronized long version() { return version; }

        private synchronized Snapshot snapshot() {
            if (current.get(key) != this) return null;
            Instant now = clock.instant();
            boolean expired = receivedAt != null && (receivedAt.isAfter(now) || now.isAfter(receivedAt.plus(TTL))
                    || observedAt == null || now.isAfter(observedAt.plus(TTL)));
            String state = !disconnected && expired ? "STALE" : status;
            return new Snapshot("PRIVATE_WS","OKX",key.owner,key.mode,generation,version,observedAt,receivedAt,
                    updatedAt,TTL,state,!"RECONCILED".equals(state), Map.copyOf(orders), Map.copyOf(fills),
                    Map.copyOf(positions), Map.copyOf(balances));
        }

        public synchronized void reconciled(long expectedVersion, boolean success) {
            if (!active()) return;
            if (!success) {
                invalidate();
            } else if (version == expectedVersion) {
                status = "RECONCILED";
                resyncRequested = false;
                updatedAt = clock.instant();
            }
        }

        public synchronized void invalidate() {
            if (!active()) return;
            version++;
            status = "DIRTY";
            updatedAt = clock.instant();
            if (!resyncRequested) {
                resyncRequested = true;
                publish(null,"RESYNC",null,updatedAt);
            }
        }

        public synchronized void disconnect() {
            current.computeIfPresent(key,(ignored,live) -> {
                if (live == this && !disconnected) {
                    pulse.invalidateAccount(key.owner());
                    disconnected = true;
                    status = "DISCONNECTED";
                    updatedAt = clock.instant();
                    version++;
                }
                return live;
            });
        }

        public void release() {
            disconnect();
            current.remove(key,this);
        }

        public synchronized Delta receive(String channel, JsonNode data, Instant received) {
            if (!active()) return new Delta(false,false,List.of());
            var accepted = new ArrayList<JsonNode>();
            boolean incomplete = !data.isArray();
            long start = version;
            for (JsonNode row : data) {
                try {
                    if ("account".equals(channel)) {
                        if (!row.path("details").isArray()) throw new IllegalArgumentException();
                        for (JsonNode detail : row.path("details")) {
                            var currency = required(detail,"ccy");
                            Instant at = observation(detail.hasNonNull("uTime") && !text(detail,"uTime").isBlank()
                                    ? detail : row, received);
                            var fields = fields(detail,"ccy","availBal","availEq","cashBal","eq","frozenBal");
                            if (fields.size() < 2) throw new IllegalArgumentException();
                            merge(balances,currency,new Fact(at,received,fields));
                        }
                        continue;
                    }
                    String symbol = required(row,"instId");
                    if (!symbol.endsWith("-SWAP") || !"SWAP".equals(row.path("instType").asText("SWAP")))
                        throw new IllegalArgumentException();
                    Instant at = observation(row,received);
                    String side = required(row,"posSide");
                    if (!Set.of("long","short","net").contains(side)) throw new IllegalArgumentException();
                    if ("positions".equals(channel)) {
                        String margin = required(row,"mgnMode");
                        if (!Set.of("isolated","cross").contains(margin)) throw new IllegalArgumentException();
                        number(row,"pos");
                        var fact = new Fact(at,received,fields(row,"instId","posSide","mgnMode","posId",
                                "pos","avgPx","availPos","lever","margin"));
                        if (merge(positions,symbol + "/" + side + "/" + margin,fact))
                            publish(symbol,"POSITION",at,received);
                    } else if ("orders".equals(channel)) {
                        String orderId = required(row,"ordId");
                        String state = required(row,"state");
                        if (!TERMINAL.contains(state) && !"partially_filled".equals(state) && !"live".equals(state))
                            throw new IllegalArgumentException();
                        if (!Set.of("buy","sell").contains(required(row,"side"))) throw new IllegalArgumentException();
                        var total = number(row,"accFillSz");
                        var size = number(row,"sz");
                        if (size.signum() <= 0 || total.signum() < 0 || total.compareTo(size) > 0
                                || "filled".equals(state) && total.compareTo(size) != 0)
                            throw new IllegalArgumentException();
                        var fact = new Fact(at,received,fields(row,"instId","posSide","side","ordId","clOrdId",
                                "state","sz","px","accFillSz","avgPx","tradeId","fillSz","fillPx","fillTime"));
                        var previous = orders.get(orderId);
                        BigDecimal prior = BigDecimal.ZERO;
                        if (previous != null) {
                            if (at.isBefore(previous.observedAt())) continue;
                            var old = previous.fields();
                            prior = new BigDecimal(old.get("accFillSz"));
                            if (!symbol.equals(old.get("instId")) || !side.equals(old.get("posSide"))
                                    || !text(row,"side").equals(old.get("side"))
                                    || old.containsKey("clOrdId") && !old.get("clOrdId").equals(text(row,"clOrdId"))
                                    || total.compareTo(prior) < 0
                                    || TERMINAL.contains(old.get("state")) && !state.equals(old.get("state"))
                                    || "partially_filled".equals(old.get("state")) && "live".equals(state))
                                throw new IllegalArgumentException();
                        }
                        boolean increasing = total.compareTo(prior) > 0;
                        String tradeId = text(row,"tradeId");
                        if (increasing && !tradeId.isBlank()) {
                            String identity = symbol + "/" + tradeId;
                            if (fills.containsKey(identity)) throw new IllegalArgumentException();
                            var execution = fields(row,"instId","ordId","tradeId","side","posSide","fillPx",
                                    "fillSz","fillTime","fillFee","fillFeeCcy","fillPnl");
                            if (execution.containsKey("fillSz") && (number(row,"fillSz").signum() <= 0
                                    || number(row,"fillSz").compareTo(total) > 0)) throw new IllegalArgumentException();
                            // One WS order frame may describe several accumulated fills but only identify
                            // the last one. Preserve that observation without inventing the missing trades.
                            remember(fills,identity,new Fact(at,received,execution));
                        }
                        if (merge(orders,orderId,fact)) {
                            accepted.add(row);
                            publish(symbol,increasing ? "FILL" : "ORDER",at,received);
                        }
                    }
                } catch (IllegalArgumentException invalid) {
                    incomplete = true;
                }
            }
            boolean changed = version != start;
            if (changed && "account".equals(channel)) publish(null,"BALANCE",observedAt,received);
            if (incomplete) invalidate();
            return new Delta(changed,incomplete,List.copyOf(accepted));
        }

        private boolean merge(Map<String,Fact> target, String id, Fact fact) {
            Fact old = target.get(id);
            if (old != null && fact.observedAt().isBefore(old.observedAt())) return false;
            remember(target,id,fact);
            if (old != null && sameEconomics(old.fields(),fact.fields(),target == orders)) return false;
            observedAt = fact.observedAt();
            receivedAt = fact.receivedAt();
            updatedAt = clock.instant();
            status = "DIRTY";
            version++;
            return true;
        }

        private void remember(Map<String,Fact> target,String id,Fact fact) {
            if (!target.containsKey(id) && target.size() >= MAX_ROWS) {
                target.remove(target.keySet().iterator().next());
                invalidate();
            }
            target.put(id,fact);
        }

        private void publish(String symbol, String cause, Instant exchange, Instant received) {
            if (active()) AuthUserContext.runAs(key.owner,
                    () -> pulse.account(key.owner,symbol,cause,exchange,received));
        }
    }

    private static boolean sameEconomics(Map<String,String> old,Map<String,String> next,boolean order) {
        if (old.equals(next)) return true;
        if (!order) return false;
        // A late fee or the last-trade fields disappearing on a heartbeat do not change exposure.
        for (String key : List.of("state","sz","px","accFillSz","avgPx")) {
            if (!java.util.Objects.equals(old.get(key),next.get(key))) return false;
        }
        return true;
    }

    private static Instant observation(JsonNode row, Instant received) {
        long time = Long.parseLong(required(row,"uTime"));
        Instant at = Instant.ofEpochMilli(time);
        if (time <= 0 || at.isAfter(received)) throw new IllegalArgumentException();
        return at;
    }

    private static String text(JsonNode node, String name) { return node.path(name).asText("").trim(); }
    private static String required(JsonNode row, String name) {
        var value = text(row,name);
        if (value.isEmpty() || value.length() > 128) throw new IllegalArgumentException();
        return value;
    }
    private static BigDecimal number(JsonNode row, String field) {
        return new BigDecimal(required(row,field));
    }
    private static Map<String,String> fields(JsonNode row, String... names) {
        Map<String,String> values = new LinkedHashMap<>();
        for (String name : names) {
            if (text(row,name).isEmpty()) continue;
            values.put(name,DECIMALS.contains(name) ? number(row,name).stripTrailingZeros().toString() : required(row,name));
        }
        return Map.copyOf(values);
    }
}

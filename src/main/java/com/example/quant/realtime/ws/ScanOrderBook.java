package com.example.quant.realtime.ws;

import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * A single OKX public books subscription. Isolated from strategy feeds and account state.
 * A sequence gap invalidates both sides. Recovery starts with a new snapshot.
 * The public checksum is deprecated; prevSeqId links updates, not seqId + 1.
 */
final class ScanOrderBook {
    private static final int LEVELS = 400;
    private static final int SCREEN = 50;
    private static final int FRESH_MS = 250;
    record Metadata(String source, String exchange, String environment, String account, String symbol,
                    Instant observedAt, Instant receivedAt, Instant updatedAt, Instant validUntil, long version) {
        boolean freshAt(Instant now) {
            return now != null && !now.isBefore(observedAt) && !now.isBefore(receivedAt)
                    && !now.isBefore(updatedAt) && !now.isAfter(validUntil);
        }
    }

    private final String symbol;
    private final String environment;
    private final Supplier<Instant> clock;
    private Metadata metadata;
    private final NavigableMap<BigDecimal, BigDecimal> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<BigDecimal, BigDecimal> asks = new TreeMap<>();
    private long sequence = -1;
    private Instant lastMessage;
    private final Instant acknowledged;
    private Instant activity;
    private BookEvent visible;

    ScanOrderBook(String symbol, Instant acknowledged, String environment, Supplier<Instant> clock) {
        this.symbol = symbol;
        this.acknowledged = acknowledged;
        this.environment = environment;
        this.clock = clock;
    }

    synchronized Metadata metadata() { return metadata; }

    synchronized boolean stalled(Instant now) {
        return activity == null ? !now.isBefore(acknowledged.plusSeconds(10))
                : !now.isBefore(activity.plusSeconds(75));
    }

    synchronized boolean apply(String action, JsonNode row, Instant arrival) {
        try {
            boolean start = "snapshot".equals(action);
            var prior = row.path("prevSeqId");
            var next = row.path("seqId");
            long millis = Long.parseLong(row.path("ts").asText());
            var at = Instant.ofEpochMilli(millis);
            if (arrival == null || millis <= 0 || !number(next) || !number(prior) || next.longValue() < 0
                    || lastMessage != null && at.isBefore(lastMessage)
                    || activity != null && arrival.isBefore(activity)) return reset();
            long id = next.longValue();
            JsonNode bidRows = row.path("bids"), askRows = row.path("asks");
            if (!bidRows.isArray() || !askRows.isArray()) return reset();
            if (start) {
                if (prior.longValue() != -1 || bidRows.isEmpty() || askRows.isEmpty()) return reset();
                reset();
            } else {
                if (!"update".equals(action) || sequence < 0 || prior.longValue() != sequence || id < sequence)
                    return reset();
                if (bidRows.isEmpty() && askRows.isEmpty()) {
                    // A no-change message proves continuity but cannot renew the price.
                    lastMessage = at;
                    activity = arrival;
                    sequence = id;
                    return true;
                }
                if (id == sequence) return reset();
            }
            if (!update(bids,bidRows,start) || !update(asks,askRows,start)
                    || bids.isEmpty() || asks.isEmpty() || bids.firstKey().compareTo(asks.firstKey()) >= 0)
                return reset();
            sequence = id;
            lastMessage = at;
            activity = arrival;
            var validUntil = (at.isBefore(arrival) ? at : arrival).plusMillis(FRESH_MS);
            metadata = new Metadata("WS/books","OKX",environment,"PUBLIC",symbol,
                    at,arrival,clock.get(),validUntil,id);
            visible = null;
            return true;
        } catch (RuntimeException invalid) {
            return reset();
        }
    }

    private boolean reset() {
        bids.clear();
        asks.clear();
        metadata = null;
        activity = lastMessage = null;
        sequence = -1;
        visible = null;
        return false;
    }

    private static boolean number(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong();
    }

    private static BigDecimal decimal(JsonNode node) {
        if (!node.isTextual()) throw new IllegalArgumentException("non-text level");
        String s = node.textValue();
        if (s.isEmpty() || s.length() > 40) throw new IllegalArgumentException("bad level length");
        for (int i=0; i<s.length(); i++) {
            char c = s.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) throw new IllegalArgumentException("bad level");
        }
        return new BigDecimal(s);
    }

    private static boolean update(NavigableMap<BigDecimal,BigDecimal> side, JsonNode rows, boolean snapshot) {
        if (rows.size() > (snapshot ? LEVELS : 2 * LEVELS)) return false;
        if (rows.isEmpty()) return true;
        var seen = new HashSet<BigDecimal>();
        BigDecimal previous = null;
        for (var row : rows) {
            if (!row.isArray() || row.size() != 4) return false;
            BigDecimal price = decimal(row.get(0)), size = decimal(row.get(1));
            if (price.signum() <= 0 || !seen.add(price.stripTrailingZeros())) return false;
            if (snapshot && (size.signum() == 0 || previous != null &&
                    (side.comparator() == null ? previous.compareTo(price) : side.comparator().compare(previous,price)) >= 0))
                return false;
            if (size.signum() == 0) side.remove(price);
            else side.put(price,size);
            previous = price;
        }
        while (side.size() > LEVELS) side.pollLastEntry();
        return true;
    }

    synchronized BookEvent quote(Instant now) {
        if (metadata == null || !metadata.freshAt(now) || bids.size() < SCREEN || asks.size() < SCREEN) return null;
        if (visible == null) visible = new BookEvent(symbol,top(bids),top(asks),null,
                metadata.observedAt(),metadata.receivedAt());
        return visible;
    }

    private static List<BookLevel> top(NavigableMap<BigDecimal,BigDecimal> side) {
        List<BookLevel> result = new ArrayList<>(SCREEN);
        for (var level : side.entrySet()) {
            result.add(new BookLevel(level.getKey(),level.getValue()));
            if (result.size() == SCREEN) break;
        }
        return List.copyOf(result);
    }
}

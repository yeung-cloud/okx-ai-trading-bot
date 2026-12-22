package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable, venue-local observation over [asOf - 5s, asOf). Contract counts, decimal funding rate,
 * percentage changes and spread in basis points are intentionally distinct. Missing numbers are null.
 * nextFundingAt is the next settlement of the quoted fundingRate (OKX fundingTime).
 */
public record FlowSnapshot(String symbol, Instant asOf, Instant observedAt, Instant receivedAt,
                           String venue, String status, Double ofi, Double normalizedOfi, Double multiOfi,
                           Double cvd, Double ofiZ, Double cvdZ, Double spreadBps, Double fundingRate,
                           Instant nextFundingAt, List<Level> bids, List<Level> asks, List<String> alerts,
                           Double bidDepth, Double askDepth, Double depthChangePct, Double priceChangePct,
                           Double openInterest, Double openInterestChangePct, Map<String, String> quality,
                           Map<String, Instant> observedTimes, Map<String, Instant> receivedTimes,
                           int bookSamples, int tradeSamples) {
    public FlowSnapshot {
        bids = List.copyOf(bids);
        asks = List.copyOf(asks);
        alerts = List.copyOf(alerts);
        quality = Map.copyOf(quality);
        observedTimes = Map.copyOf(observedTimes);
        receivedTimes = Map.copyOf(receivedTimes);
    }

    public static FlowSnapshot unavailable(String symbol, Instant asOf, String venue, String reason) {
        return new FlowSnapshot(symbol, asOf, null, null, venue, reason, null, null, null, null, null, null,
                null, null, null, List.of(), List.of(), List.of(), null, null, null, null, null, null,
                Map.of("books5", reason, "trades", reason, "open-interest", reason, "funding-rate", reason,
                        "ofi", reason, "cvd", reason, "ofiZ", reason, "cvdZ", reason,
                        "normalizedOfi", reason, "multiOfi", reason), Map.of(), Map.of(), 0, 0);
    }

    /** An exchange settlement or a channel lifetime can fall between consecutive one-second seals. */
    FlowSnapshot visibleAt(Instant cutoff) {
        if (cutoff.equals(asOf)) return this;
        boolean book = expired("books5", cutoff, FlowWindow.BOOK_LIFETIME);
        boolean tape = expired("trades", cutoff, FlowWindow.TRADE_LIFETIME);
        boolean oi = expired("open-interest", cutoff, FlowWindow.INTEREST_LIFETIME);
        boolean rate = expired("funding-rate", cutoff, FlowWindow.FUNDING_LIFETIME)
                || nextFundingAt != null && !nextFundingAt.isAfter(cutoff);
        if (!(book || tape || oi || rate)) return this;
        var fields = new HashMap<>(quality);
        var valid = new ArrayList<>(alerts);
        if (book) {
            for (String key : List.of("books5", "ofi", "normalizedOfi", "multiOfi", "ofiZ")) fields.put(key, "STALE");
            valid.removeAll(List.of("WIDE_SPREAD", "DEPTH_DROP", "PRICE_JUMP", "OFI_EXTREME", "PRICE_CVD_DIVERGENCE"));
        }
        if (tape) {
            for (String key : List.of("trades", "cvd", "cvdZ")) fields.put(key, "STALE");
            valid.removeAll(List.of("CVD_EXTREME", "PRICE_CVD_DIVERGENCE"));
        }
        if (oi) {
            fields.put("open-interest", "STALE");
            valid.remove("OI_JUMP");
        }
        if (rate) {
            fields.put("funding-rate", "STALE");
            valid.remove("FUNDING_EXTREME");
        }
        return new FlowSnapshot(symbol, asOf, observedAt, receivedAt, venue, book || tape ? "STALE" : status,
                book ? null : ofi, book ? null : normalizedOfi, book ? null : multiOfi, tape ? null : cvd,
                book ? null : ofiZ, tape ? null : cvdZ, book ? null : spreadBps, rate ? null : fundingRate,
                rate ? null : nextFundingAt, book ? List.of() : bids, book ? List.of() : asks, valid,
                book ? null : bidDepth, book ? null : askDepth, book ? null : depthChangePct, book ? null : priceChangePct,
                oi ? null : openInterest, oi ? null : openInterestChangePct, fields, observedTimes, receivedTimes,
                book ? 0 : bookSamples, tape ? 0 : tradeSamples);
    }

    private boolean expired(String channel, Instant cutoff, int lifetime) {
        if (!"OK".equals(quality.get(channel))) return false;
        Instant oldest = cutoff.minusSeconds(lifetime);
        return observedTimes.getOrDefault(channel, Instant.MIN).isBefore(oldest)
                || receivedTimes.getOrDefault(channel, Instant.MIN).isBefore(oldest);
    }
}

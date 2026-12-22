package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Single writer. Changes are accumulated on the local receipt clock after checking the exchange
 * timestamp. Five fixed-size one-second buckets avoid retaining the trade tape or scanning history.
 */
final class FlowWindow {
    private static final int WIDTH = 5;
    private static final int MAX_PRINTS = 16_384;
    static final int BOOK_LIFETIME = 3;
    static final int TRADE_LIFETIME = 5;
    static final int INTEREST_LIFETIME = 15;
    static final int FUNDING_LIFETIME = 120;
    private final String symbol;
    private final String venue;
    private final Consumer<FlowSnapshot> publish;
    private final Bucket[] buckets = new Bucket[WIDTH];
    private final Baseline[] ofiHistory = new Baseline[WIDTH];
    private final Baseline[] cvdHistory = new Baseline[WIDTH];
    private final LinkedHashMap<String, Print> prints = new LinkedHashMap<>();
    private long second;
    private Instant lastReceipt;
    private Book book;
    private Print trade;
    private Instant firstTrade;
    private Point interest;
    private Point funding;
    private Instant settlement;
    private String interestError;
    private String fundingError;
    private String failure;
    private Instant restartUntil;

    private record Stamp(Instant exchange, Instant receipt) {
        boolean stale(Instant at, int age) {
            return exchange.isBefore(at.minusSeconds(age)) || receipt.isBefore(at.minusSeconds(age));
        }
        boolean gap(Stamp previous, int age) {
            return exchange.isAfter(previous.exchange.plusSeconds(age)) || receipt.isAfter(previous.receipt.plusSeconds(age));
        }
    }
    private record Point(Stamp stamp, double value) {}
    private record Print(Stamp stamp, double signedSize) {}
    private record Book(Stamp stamp, long sequence, List<Level> bids, List<Level> asks, double bidDepth, double askDepth) {
        double mid() { return (bids.get(0).price() + asks.get(0).price()) / 2; }
        double spread() { return (asks.get(0).price() - bids.get(0).price()) * 10000 / mid(); }
        double depth() { return bidDepth + askDepth; }
    }
    private static final class Bucket {
        final Book opening;
        final Point openingInterest;
        double ofi, magnitude, multi, cvd, volume;
        int books, trades;
        Bucket(Book opening, Point interest) {
            this.opening = opening;
            this.openingInterest = interest;
        }
    }

    FlowWindow(String symbol, String venue, Instant subscribedAt, Consumer<FlowSnapshot> publish) {
        this.symbol = symbol;
        this.venue = venue;
        this.publish = publish;
        this.second = subscribedAt.getEpochSecond();
        this.lastReceipt = subscribedAt;
        buckets[slot(second)] = new Bucket(null, null);
    }

    private static int slot(long s) { return Math.floorMod(s, WIDTH); }

    void advance(Instant now) {
        long end = now.getEpochSecond();
        if (end - second > 10) {
            // Never backfill a delayed processor by manufacturing uninterrupted windows.
            second = end;
            reset("GAP", now);
            return;
        }
        while (second < end) {
            long boundary = second + 1;
            publish.accept(closed(Instant.ofEpochSecond(boundary)));
            second = boundary;
            buckets[slot(second)] = new Bucket(book, interest);
        }
    }

    private boolean accept(String channel, Instant observed, Instant received, Stamp prior, int maxAge) {
        advance(received);
        String error = observed == null ? "INVALID"
                : received.isBefore(lastReceipt) || received.getEpochSecond() < second ? "OUT_OF_ORDER"
                : observed.isAfter(received) ? "CLOCK_SKEW"
                : prior != null && observed.isBefore(prior.exchange) ? "OUT_OF_ORDER"
                : observed.isBefore(received.minusSeconds(maxAge)) ? "STALE" : null;
        if (error != null) {
            fault(channel, error, received);
            return false;
        }
        lastReceipt = received;
        return true;
    }

    void fault(String channel, String reason, Instant at) {
        advance(at);
        // A clock correction or a delayed callback may invalidate the present, never rewrite the past.
        if (at.getEpochSecond() < second) at = Instant.ofEpochSecond(second);
        if (at.isBefore(lastReceipt)) at = lastReceipt;
        lastReceipt = at;
        switch (channel) {
            case "open-interest" -> { interest = null; interestError = reason; }
            case "funding-rate" -> { funding = null; settlement = null; fundingError = reason; }
            default -> reset(reason, at);
        }
    }

    private void reset(String reason, Instant at) {
        boolean alreadyUnavailable = reason.equals(failure) && at.isBefore(restartUntil);
        book = null;
        trade = null;
        firstTrade = null;
        prints.clear();
        Arrays.fill(buckets, null);
        Arrays.fill(ofiHistory, null);
        Arrays.fill(cvdHistory, null);
        buckets[slot(second)] = new Bucket(null, interest);
        failure = reason;
        restartUntil = at.plusSeconds(WIDTH);
        if (!alreadyUnavailable) publish.accept(FlowSnapshot.unavailable(symbol, at, venue, reason));
    }

    void book(Instant observed, Instant received, long sequence, List<Level> bids, List<Level> asks) {
        if (!accept("books5", observed, received, book == null ? null : book.stamp, BOOK_LIFETIME)) return;
        if (bids.size() != 5 || asks.size() != 5) { reset("TRUNCATED", received); return; }
        if (bids.get(0).price() >= asks.get(0).price()) { reset("INVALID", received); return; }
        double bidDepth = 0, askDepth = 0;
        for (int i = 0; i < 5; i++) {
            var b = bids.get(i);
            var a = asks.get(i);
            if (b.price() < 1e-30 || a.price() > 1e30 || b.size() > 1e30 || a.size() > 1e30
                    || i > 0 && (b.price() >= bids.get(i - 1).price() || a.price() <= asks.get(i - 1).price())) {
                reset("INVALID", received);
                return;
            }
            bidDepth += b.size();
            askDepth += a.size();
        }
        var stamp = new Stamp(observed, received);
        if (book != null) {
            // books5 is a snapshot channel: forward sequence jumps are normal, not missing deltas.
            boolean sequenced = sequence >= 0 && book.sequence >= 0;
            if (sequenced && sequence < book.sequence) { reset("OUT_OF_ORDER", received); return; }
            if (sequenced ? sequence == book.sequence : observed.equals(book.stamp.exchange)) {
                if (!bids.equals(book.bids) || !asks.equals(book.asks)) reset("CONFLICT", received);
                return;
            }
            if (stamp.gap(book.stamp, BOOK_LIFETIME)) reset("GAP", received);
        }
        Bucket bucket = buckets[slot(second)];
        if (book != null) {
            for (int i = 0; i < 5; i++) {
                double bid = change(book.bids.get(i), bids.get(i), true);
                double ask = change(book.asks.get(i), asks.get(i), false);
                if (i == 0) {
                    bucket.ofi += bid - ask;
                    bucket.magnitude += Math.abs(bid) + Math.abs(ask);
                }
                bucket.multi += (bid - ask) / (i + 1);
            }
        }
        bucket.books++;
        book = new Book(stamp, sequence, List.copyOf(bids), List.copyOf(asks), bidDepth, askDepth);
    }

    private static double change(Level previous, Level latest, boolean bid) {
        if (latest.price() == previous.price()) return latest.size() - previous.size();
        return (latest.price() > previous.price()) == bid ? latest.size() : -previous.size();
    }

    void trade(Instant observed, Instant received, String id, double signedContracts) {
        var existing = prints.get(id);
        if (existing != null) {
            if (!existing.stamp.exchange.equals(observed) || existing.signedSize != signedContracts)
                fault("trades", "CONFLICT", received);
            return;
        }
        if (!accept("trades", observed, received, trade == null ? null : trade.stamp, TRADE_LIFETIME)) return;
        if (id == null || id.isBlank() || id.length() > 48 || !Double.isFinite(signedContracts)
                || signedContracts == 0 || Math.abs(signedContracts) > 1e30) { reset("INVALID", received); return; }
        var stamp = new Stamp(observed, received);
        if (trade != null && stamp.gap(trade.stamp, TRADE_LIFETIME)) reset("GAP", received);
        Instant oldest = received.minusSeconds(WIDTH);
        var iter = prints.values().iterator();
        while (iter.hasNext() && iter.next().stamp.receipt.isBefore(oldest)) iter.remove();
        if (prints.size() >= MAX_PRINTS) { reset("TRUNCATED", received); return; }
        if (firstTrade == null) firstTrade = received;
        trade = new Print(stamp, signedContracts);
        prints.put(id, trade);
        Bucket bucket = buckets[slot(second)];
        bucket.cvd += signedContracts;
        bucket.volume += Math.abs(signedContracts);
        bucket.trades++;
    }

    void interest(Instant observed, Instant received, double contracts) {
        if (!accept("open-interest", observed, received, interest == null ? null : interest.stamp, INTEREST_LIFETIME)) return;
        if (!Double.isFinite(contracts) || contracts < 0 || contracts > 1e30) {
            fault("open-interest", "INVALID", received);
            return;
        }
        interestError = null;
        interest = new Point(new Stamp(observed, received), contracts);
    }

    void funding(Instant observed, Instant received, double ratio, Instant fundingTime) {
        if (!accept("funding-rate", observed, received, funding == null ? null : funding.stamp, FUNDING_LIFETIME)) return;
        if (!Double.isFinite(ratio) || Math.abs(ratio) > 1 || fundingTime == null || !fundingTime.isAfter(received)) {
            fault("funding-rate", "INVALID", received);
            return;
        }
        fundingError = null;
        funding = new Point(new Stamp(observed, received), ratio);
        settlement = fundingTime;
    }

    private FlowSnapshot closed(Instant t) {
        if (failure != null && t.isBefore(restartUntil)) return FlowSnapshot.unavailable(symbol, t, venue, failure);
        var observed = new LinkedHashMap<String, Instant>();
        var received = new LinkedHashMap<String, Instant>();
        var quality = new LinkedHashMap<String, String>();
        boolean haveBook = valid("books5", book == null ? null : book.stamp, BOOK_LIFETIME, null, t, quality, observed, received);
        boolean haveTape = valid("trades", trade == null ? null : trade.stamp, TRADE_LIFETIME, null, t, quality, observed, received);
        boolean haveOi = valid("open-interest", interest == null ? null : interest.stamp, INTEREST_LIFETIME,
                interestError, t, quality, observed, received);
        boolean haveRate = valid("funding-rate", funding == null ? null : funding.stamp, FUNDING_LIFETIME,
                fundingError, t, quality, observed, received);
        if (haveRate && !settlement.isAfter(t)) {
            quality.put("funding-rate", "STALE");
            haveRate = false;
        }

        int phase = slot(t.getEpochSecond());
        var opening = buckets[phase];
        Instant start = t.minusSeconds(WIDTH);
        double ofi = 0, magnitude = 0, multi = 0, cvd = 0, volume = 0;
        int books = 0, trades = 0;
        for (Bucket b : buckets) if (b != null) {
            ofi += b.ofi;
            magnitude += b.magnitude;
            multi += b.multi;
            cvd += b.cvd;
            volume += b.volume;
            books += b.books;
            trades += b.trades;
        }
        boolean fullBook = haveBook && opening != null && opening.opening != null
                && !opening.opening.stamp.stale(start, BOOK_LIFETIME) && books > 0;
        boolean fullTape = haveTape && !firstTrade.isAfter(start) && trades > 0;
        quality.put("ofi", fullBook ? "OK" : haveBook ? "WARMING_UP" : quality.get("books5"));
        quality.put("cvd", fullTape ? "OK" : haveTape ? "WARMING_UP" : quality.get("trades"));
        quality.put("normalizedOfi", fullBook && magnitude == 0 ? "ZERO_ACTIVITY" : quality.get("ofi"));
        quality.put("multiOfi", quality.get("ofi"));
        Double ofiZ = z(ofiHistory, phase, fullBook ? ofi : null, quality, "ofi");
        Double cvdZ = z(cvdHistory, phase, fullTape ? cvd : null, quality, "cvd");
        Double spread = haveBook ? book.spread() : null;
        Double depth = fullBook ? percent(book.depth(), opening.opening.depth()) : null;
        Double price = fullBook ? percent(book.mid(), opening.opening.mid()) : null;
        Double oiChange = haveOi && opening != null && opening.openingInterest != null
                && !opening.openingInterest.stamp.stale(start, INTEREST_LIFETIME)
                ? percent(interest.value, opening.openingInterest.value) : null;
        var alerts = new ArrayList<String>();
        if (spread != null && spread >= 10) alerts.add("WIDE_SPREAD");
        if (depth != null && depth <= -35) alerts.add("DEPTH_DROP");
        if (price != null && Math.abs(price) >= 1) alerts.add("PRICE_JUMP");
        if (price != null && fullTape && Math.abs(price) >= 0.05 && cvd * price < 0
                && Math.abs(cvd) >= volume * 0.4) alerts.add("PRICE_CVD_DIVERGENCE");
        if (ofiZ != null && Math.abs(ofiZ) >= 3) alerts.add("OFI_EXTREME");
        if (cvdZ != null && Math.abs(cvdZ) >= 3) alerts.add("CVD_EXTREME");
        if (oiChange != null && Math.abs(oiChange) >= 2) alerts.add("OI_JUMP");
        if (haveRate && Math.abs(funding.value) >= 0.001) alerts.add("FUNDING_EXTREME");

        String status = "STALE".equals(quality.get("books5")) || "STALE".equals(quality.get("trades")) ? "STALE"
                : !haveBook || !haveTape ? "PARTIAL"
                : quality.containsValue("WARMING_UP") ? "WARMING_UP"
                : ofiZ == null || cvdZ == null ? "PARTIAL" : "OK";
        return new FlowSnapshot(symbol, t, latest(observed), latest(received), venue, status,
                fullBook ? ofi : null, fullBook && magnitude > 0 ? ofi / magnitude : null,
                fullBook ? multi : null, fullTape ? cvd : null, ofiZ, cvdZ, spread,
                haveRate ? funding.value : null, haveRate ? settlement : null,
                haveBook ? book.bids : List.of(), haveBook ? book.asks : List.of(), alerts,
                haveBook ? book.bidDepth : null, haveBook ? book.askDepth : null, depth, price,
                haveOi ? interest.value : null, oiChange, quality, observed, received, books, trades);
    }

    private static Double percent(double latest, double before) {
        if (before <= 0) return null;
        double value = (latest - before) / before * 100;
        return Double.isFinite(value) ? value : null;
    }

    private static Instant latest(Map<String, Instant> times) {
        return times.values().stream().max(Instant::compareTo).orElse(null);
    }

    private static boolean valid(String channel, Stamp stamp, int lifetime, String error, Instant t,
                                 Map<String,String> quality, Map<String,Instant> observed, Map<String,Instant> received) {
        if (stamp == null || !stamp.exchange.isBefore(t) || !stamp.receipt.isBefore(t)) {
            quality.put(channel, error == null ? "MISSING" : error);
            return false;
        }
        observed.put(channel, stamp.exchange);
        received.put(channel, stamp.receipt);
        boolean valid = !stamp.stale(t, lifetime);
        quality.put(channel, valid ? "OK" : "STALE");
        return valid;
    }

    private static Double z(Baseline[] history, int phase, Double value, Map<String,String> quality, String name) {
        if (value == null) {
            history[phase] = null;
            quality.put(name + "Z", quality.get(name));
            return null;
        }
        var baseline = history[phase];
        if (baseline == null) history[phase] = baseline = new Baseline();
        Double score = baseline.before(value);
        quality.put(name + "Z", score != null ? "OK" : baseline.size < 5 ? "WARMING_UP" : "NO_VARIANCE");
        baseline.add(value);
        return score;
    }

    /** Each phase advances every five seconds. None of the reference periods overlaps the scored window. */
    private static final class Baseline {
        private final double[] samples = new double[24];
        private int size, cursor;
        private double mean, m2;

        private Double before(double value) {
            if (size < 5 || m2 <= 0) return null;
            double sigma = Math.sqrt(m2 / size);
            if (sigma <= Math.ulp(mean) * 8) return null;
            double z = (value - mean) / sigma;
            return Double.isFinite(z) ? z : null;
        }

        private void add(double value) {
            if (size == samples.length) {
                double old = samples[cursor];
                double newMean = mean - (old - mean) / (size - 1);
                double remaining = m2 - (old - mean) * (old - newMean);
                // Removing an outlier can cancel every significant bit. Rebuild from the bounded
                // ring on cancellation or once per full turn to limit accumulated rounding error.
                if (cursor == 0 || remaining < m2 * 1e-8) {
                    samples[cursor] = value;
                    cursor = (cursor + 1) % samples.length;
                    size = 0;
                    mean = m2 = 0;
                    for (double sample : samples) include(sample);
                    return;
                }
                size--;
                mean = newMean;
                m2 = remaining;
            }
            samples[cursor] = value;
            cursor = (cursor + 1) % samples.length;
            include(value);
        }

        private void include(double value) {
            double delta = value - mean;
            mean += delta / (++size);
            m2 += delta * (value - mean);
        }
    }
}

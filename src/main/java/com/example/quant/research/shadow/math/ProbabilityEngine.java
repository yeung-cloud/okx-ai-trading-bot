package com.example.quant.research.shadow.math;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Online, per-symbol, three-class estimates for one horizon. All timestamps are event data:
 * there is no wall clock. Feed matured labels in increasing signal order and nondecreasing
 * receipt order per symbol. Retries, revisions and out-of-order labels never update the model.
 *
 * Each label first gets a prediction built from receipts strictly before its original signal.
 * Only after that prediction is frozen does the label enter the training and scoring windows.
 * The calibration pool is per symbol, across the groups actually selected at prediction time.
 */
public final class ProbabilityEngine {
    private static final int MIN_SAMPLES = 30;
    private static final int MIN_CALIBRATION = 30;
    private static final int WINDOW = 512;
    private static final int BLOCK = 32;
    private static final int MAX_SYMBOLS = 1024;
    private static final int BINS = 10;
    private static final double PRIOR_WEIGHT = 20;
    private static final String[] GROUPS = {"SYMBOL_REGIME_SIDE_FLOW", "SYMBOL_REGIME_SIDE", "SYMBOL_REGIME", "SYMBOL"};

    private final Duration horizon;
    private final Map<String, History> histories = new HashMap<>();

    public ProbabilityEngine() { this(30); }

    public ProbabilityEngine(int horizonMinutes) {
        if (horizonMinutes <= 0) throw new IllegalArgumentException("Non-positive horizon");
        horizon = Duration.ofMinutes(horizonMinutes);
    }

    public record Condition(String symbol, String regime, String programSide, String flowBucket) {
        public Condition {
            symbol = normalize(symbol);
            regime = normalize(regime);
            programSide = normalize(programSide);
            flowBucket = normalize(flowBucket);
        }

        private static String normalize(String value) {
            return value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        }

        private boolean valid() {
            return !symbol.isBlank() && symbol.length() <= 64 && regime.length() <= 64
                    && programSide.length() <= 64 && flowBucket.length() <= 64;
        }
    }

    /** Return of the underlying in basis points, signed independently of the program side. */
    public record Observation(Condition condition, Instant at, Instant availableAt, double returnBps) {}

    public record Distribution(double pUp, double pDown, double pFlat) {
        boolean valid() {
            return pUp >= 0 && pUp <= 1 && pDown >= 0 && pDown <= 1 && pFlat >= 0 && pFlat <= 1
                    && Math.abs(pUp + pDown + pFlat - 1) < 1e-12;
        }
        private int top() { return pUp >= pDown && pUp >= pFlat ? 0 : pDown >= pFlat ? 1 : 2; }
        private double confidence() { return Math.max(pUp, Math.max(pDown, pFlat)); }
        private int cell() { return top() * BINS + bin(confidence()); }
    }

    /** Nominal 95% Wilson interval for an empirical marginal, not a trading guarantee. */
    public record Interval(double low, double high) {}

    /** Equal-width bins for the largest calibrated probability versus top-class accuracy. */
    public record ReliabilityBin(int index, int samples, Double predicted, Double observed) {}

    public record Forecast(Distribution raw, Distribution calibrated, int samples, Double meanUpBps,
                           Double meanDownBps, String group, Instant trainedThrough,
                           List<ReliabilityBin> reliability, Double brier, Double ece,
                           Interval upInterval, Interval downInterval, List<String> missing) {
        public Forecast {
            reliability = List.copyOf(reliability);
            missing = List.copyOf(missing);
        }
        public boolean available() {
            return missing.isEmpty() && samples >= MIN_SAMPLES && trainedThrough != null
                    && raw != null && raw.valid() && calibrated != null && calibrated.valid()
                    && meanUpBps != null && Double.isFinite(meanUpBps) && meanUpBps > 0
                    && meanDownBps != null && Double.isFinite(meanDownBps) && meanDownBps < 0;
        }
        public String reason() {
            if (!missing.isEmpty()) return missing.get(0);
            return available() ? null : "INVALID_FORECAST";
        }
    }

    /** Returns false without mutation if the event is malformed, immature, duplicate or out of order. */
    public synchronized boolean observe(Observation sample) {
        if (sample == null || sample.condition() == null || !sample.condition().valid()
                || sample.at() == null || sample.availableAt() == null
                || Duration.between(sample.at(), sample.availableAt()).compareTo(horizon) < 0
                || !Double.isFinite(sample.returnBps()) || sample.returnBps() < -10_000
                || sample.returnBps() > Double.MAX_VALUE / (2 * WINDOW)) return false;

        Condition condition = sample.condition();
        History history = histories.get(condition.symbol());
        if (history == null) {
            // Do not evict a symbol's ordering watermark and then accept old duplicates as new.
            if (histories.size() >= MAX_SYMBOLS) return false;
            history = new History();
            histories.put(condition.symbol(), history);
        }
        Observation last = history.last;
        if (last != null && (!sample.at().isAfter(last.at())
                || sample.availableAt().isBefore(last.availableAt()))) return false;

        var prior = history.before(condition, sample.at());
        var prediction = prior.prediction();
        history.append(new Point(sample, prediction));
        return true;
    }

    /** The selected sample is a subset of the last 512 visible observations for this symbol. */
    public synchronized Forecast forecast(Condition condition, Instant asOf) {
        if (condition == null || !condition.valid() || asOf == null) return empty("INVALID_QUERY");
        var history = histories.get(condition.symbol());
        return history == null ? empty("NO_OBSERVATIONS") : history.before(condition, asOf).forecast();
    }

    private static Forecast empty(String reason) {
        return new Forecast(null, null, 0, null, null, "NONE", null, List.of(),
                null, null, null, null, List.of(reason));
    }

    private static int bin(double p) { return Math.min(BINS - 1, (int) (p * BINS)); }

    private static Interval wilson(int successes, int n) {
        double z = 1.959963984540054;
        double p = (double) successes / n;
        double center = (p + z * z / (2 * n)) / (1 + z * z / n);
        double span = z * Math.sqrt((p * (1 - p) + z * z / (4 * n)) / n) / (1 + z * z / n);
        return new Interval(successes == 0 ? 0 : Math.max(0, center - span),
                successes == n ? 1 : Math.min(1, center + span));
    }

    private record Key(String regime, String side, String flow) {
        private static final Key SYMBOL = new Key("", "", "");
        private static Key[] groups(Condition c) {
            Key[] keys = new Key[GROUPS.length];
            keys[3] = SYMBOL;
            if (c.regime().isEmpty()) return keys;
            keys[2] = new Key(c.regime(), "", "");
            if (c.programSide().isEmpty()) return keys;
            keys[1] = new Key(c.regime(), c.programSide(), "");
            if (!c.flowBucket().isEmpty()) keys[0] = new Key(c.regime(), c.programSide(), c.flowBucket());
            return keys;
        }
    }

    private static final class Counts {
        int n, up, down;
        double gains, losses;
        void add(double bps) {
            n++;
            if (bps > 0) { up++; gains += bps; }
            if (bps < 0) { down++; losses += bps; }
        }
        void merge(Counts c) {
            if (c == null) return;
            n += c.n;
            up += c.up;
            down += c.down;
            gains += c.gains;
            losses += c.losses;
        }
        Distribution raw() {
            return new Distribution((double) up / n, (double) down / n, (double) (n - up - down) / n);
        }
    }

    private record Prediction(int cell, Distribution calibrated) {}
    private record Point(Observation event, Prediction prediction) {}

    private static final class Calibration {
        // For each (raw top class, confidence bin), retain all three realized frequencies.
        final int[] outcomes = new int[3 * BINS * 3];
        final int[] scored = new int[BINS];
        final int[] correct = new int[BINS];
        final double[] confidence = new double[BINS];
        int pairs, evaluated;
        double loss;

        void add(Point point) {
            Prediction prediction = point.prediction();
            if (prediction == null) return;
            double ret = point.event().returnBps();
            int outcome = ret > 0 ? 0 : ret < 0 ? 1 : 2;
            outcomes[prediction.cell() * 3 + outcome]++;
            pairs++;
            Distribution p = prediction.calibrated();
            if (p == null) return;
            int bin = bin(p.confidence());
            evaluated++;
            scored[bin]++;
            confidence[bin] += p.confidence();
            if (p.top() == outcome) correct[bin]++;
            // Multiclass Brier score, range [0, 2], on previously unseen labels only.
            loss += square(p.pUp() - (outcome == 0 ? 1 : 0))
                    + square(p.pDown() - (outcome == 1 ? 1 : 0))
                    + square(p.pFlat() - (outcome == 2 ? 1 : 0));
        }

        private static double square(double x) { return x * x; }

        void merge(Calibration other) {
            if (other.pairs == 0) return;
            pairs += other.pairs;
            evaluated += other.evaluated;
            loss += other.loss;
            for (int i = 0; i < outcomes.length; i++) outcomes[i] += other.outcomes[i];
            for (int i = 0; i < BINS; i++) {
                scored[i] += other.scored[i];
                correct[i] += other.correct[i];
                confidence[i] += other.confidence[i];
            }
        }

        Distribution calibrate(Distribution raw) {
            if (pairs < MIN_CALIBRATION) return null;
            int offset = raw.cell() * 3;
            int up = outcomes[offset], down = outcomes[offset+1], flat = outcomes[offset+2];
            double total = up + down + flat + PRIOR_WEIGHT;
            return new Distribution((up + PRIOR_WEIGHT * raw.pUp()) / total,
                    (down + PRIOR_WEIGHT * raw.pDown()) / total,
                    (flat + PRIOR_WEIGHT * raw.pFlat()) / total);
        }

        List<ReliabilityBin> reliability() {
            var bins = new ArrayList<ReliabilityBin>(BINS);
            for (int i=0; i<BINS; i++) {
                int n = scored[i];
                bins.add(new ReliabilityBin(i, n, n == 0 ? null : confidence[i] / n,
                        n == 0 ? null : (double) correct[i] / n));
            }
            return bins;
        }

        Double ece() {
            if (evaluated == 0) return null;
            double total = 0;
            for (int i=0; i<BINS; i++) total += Math.abs(correct[i] - confidence[i]);
            return total / evaluated;
        }
    }

    private static final class Slice {
        final Key[] keys;
        final Counts[] counts = {new Counts(), new Counts(), new Counts(), new Counts()};
        final Calibration calibration = new Calibration();
        Instant through;
        boolean expired;
        Slice(Condition c) { keys = Key.groups(c); }

        void add(Point point) {
            Condition c = point.event().condition();
            double value = point.event().returnBps();
            counts[3].add(value);
            if (keys[2] != null && keys[2].regime().equals(c.regime())) {
                counts[2].add(value);
                if (keys[1] != null && keys[1].side().equals(c.programSide())) {
                    counts[1].add(value);
                    if (keys[0] != null && keys[0].flow().equals(c.flowBucket())) counts[0].add(value);
                }
            }
            calibration.add(point);
        }

        void merge(Block block) {
            for (int i=0; i<keys.length; i++) {
                if (keys[i] != null) counts[i].merge(block.groups.get(keys[i]));
            }
            calibration.merge(block.calibration);
        }

        int group() {
            for (int i=0; i<counts.length; i++) if (counts[i].n >= MIN_SAMPLES) return i;
            return counts.length - 1;
        }

        Prediction prediction() {
            Counts c = counts[group()];
            if (expired || c.n < MIN_SAMPLES) return null;
            Distribution raw = c.raw();
            return new Prediction(raw.cell(), calibration.calibrate(raw));
        }

        Forecast forecast() {
            if (expired) return empty("HISTORY_EXPIRED");
            int group = group();
            Counts c = counts[group];
            if (c.n == 0) return empty("NO_OBSERVATIONS");
            var gaps = new ArrayList<String>();
            var raw = c.raw();
            Distribution adjusted = c.n < MIN_SAMPLES ? null : calibration.calibrate(raw);
            if (c.n < MIN_SAMPLES) gaps.add("INSUFFICIENT_SAMPLES");
            else if (adjusted == null) gaps.add("INSUFFICIENT_CALIBRATION");
            if (c.up == 0) gaps.add("NO_UP_RETURNS");
            if (c.down == 0) gaps.add("NO_DOWN_RETURNS");
            return new Forecast(raw, adjusted, c.n, c.up == 0 ? null : c.gains / c.up,
                    c.down == 0 ? null : c.losses / c.down, GROUPS[group], through,
                    calibration.reliability(), calibration.evaluated == 0 ? null : calibration.loss / calibration.evaluated,
                    calibration.ece(), wilson(c.up,c.n), wilson(c.down,c.n), gaps);
        }
    }

    /**
     * Non-overlapping 32-event blocks. A query merges at most 16 full summaries and reads
     * individual labels only at the two partial boundaries. No fitting or history replay.
     */
    private static final class Block {
        final Point[] points = new Point[BLOCK];
        final Map<Key, Counts> groups = new HashMap<>();
        final Calibration calibration = new Calibration();
        int size;
        void append(Point point) {
            points[size++] = point;
            for (var key : Key.groups(point.event().condition())) {
                if (key != null) groups.computeIfAbsent(key, ignored -> new Counts()).add(point.event().returnBps());
            }
            calibration.add(point);
        }
        Instant receipt(int i) { return points[i].event().availableAt(); }
    }

    private static final class History {
        final ArrayDeque<Block> blocks = new ArrayDeque<>();
        Observation last;
        boolean evicted;

        void append(Point point) {
            if (blocks.isEmpty() || blocks.getLast().size == BLOCK) {
                blocks.addLast(new Block());
                if (blocks.size() > 2 * WINDOW / BLOCK + 1) {
                    blocks.removeFirst();
                    evicted = true;
                }
            }
            blocks.getLast().append(point);
            last = point.event();
        }

        Slice before(Condition condition, Instant asOf) {
            var slice = new Slice(condition);
            int remaining = WINDOW;
            for (var it = blocks.descendingIterator(); remaining > 0 && it.hasNext();) {
                Block block = it.next();
                if (!block.receipt(0).isBefore(asOf)) continue;
                int end = block.size;
                while (end > 0 && !block.receipt(end-1).isBefore(asOf)) end--;
                if (slice.through == null) slice.through = block.receipt(end-1);
                int start = Math.max(0, end - remaining);
                // Always add a partial block in the same order, even after later appends.
                if (start == 0 && end == BLOCK) slice.merge(block);
                else for (int i=start; i<end; i++) slice.add(block.points[i]);
                remaining -= end-start;
            }
            slice.expired = evicted && remaining > 0;
            return slice;
        }
    }
}

package com.example.quant.research.shadow;

import com.example.quant.research.shadow.flow.FlowSnapshot;
import com.example.quant.research.shadow.flow.Level;
import com.example.quant.research.shadow.math.EdgeEngine;
import com.example.quant.research.shadow.math.EdgeEngine.Result;
import com.example.quant.research.shadow.math.ProbabilityEngine;
import com.example.quant.research.shadow.math.ProbabilityEngine.Condition;
import com.example.quant.research.shadow.math.ProbabilityEngine.Forecast;
import com.example.quant.research.shadow.math.ProbabilityEngine.Observation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Read-only research arithmetic. Predictions consume only a frozen decision and earlier receipts.
 * Labels are supplied separately by the caller at its read cutoff. No system clock or external IO.
 */
public final class ShadowAnalysis {
    private ShadowAnalysis() {}
    private static final int PRIMARY = 30;
    private static final int ONLINE_SECONDS = 60;
    private static final String ASSUMPTION = "fundingAssumption";
    private static final String ZERO_FUNDING = "MODELED_ZERO_FUNDING";
    private static final String RATE = "funding-rate";
    private static final EdgeEngine EDGE = new EdgeEngine();

    public record Input(long eventId, String decisionId, String symbol, String stage, String programSide,
                        String regime, Instant asOf, double reference, FlowSnapshot flow) {
        public Input {
            Objects.requireNonNull(asOf);
            symbol = upper(symbol);
            stage = upper(stage);
            programSide = upper(programSide);
            regime = upper(regime);
            flow = visibleFlow(symbol, asOf, flow);
        }
    }

    /** The underlying's signed move, independent of the program direction. */
    public record Label(int minutes, String status, Instant availableAt, Double moveBps) {}
    public record Ai(String status, String direction, String stance, String reason, Instant generatedAt) {}
    public record Prediction(Forecast forecast, Result edge, Instant generatedAt) {}
    public record Comparison(int minutes, String status, Instant availableAt, Double moveBps,
                             Double longBps, Double shortBps, Double flatBps,
                             Double programBps, Double mathBps, Double aiBps) {}
    public record ShadowRow(long eventId, String decisionId, String symbol, String stage, String programSide,
                            String regime, Instant asOf, Instant generatedAt, String version, Double reference,
                            FlowSnapshot flow, Forecast forecast, Result edge, Ai ai,
                            List<Comparison> comparisons, String source) {
        public ShadowRow { comparisons = List.copyOf(comparisons); }
    }
    public record Summary(int samples, int scored, int mathScored, int aiScored, int disagreements, int paired,
                          Double programMeanBps, Double mathMeanBps, Double aiMeanBps,
                          int rejected, int avoidedLosses, int missedGains) {}

    public static ProbabilityEngine model() { return new ProbabilityEngine(PRIMARY); }

    public static boolean observe(ProbabilityEngine model, Input in, Label label) {
        if (in == null || label == null || label.minutes() != PRIMARY || !mature(in, label)) return false;
        return model.observe(new Observation(condition(in), in.asOf(), label.availableAt(), label.moveBps()));
    }

    public static Prediction predict(ProbabilityEngine model, Input in, Instant generatedAt) {
        Forecast f = model.forecast(condition(in), in.asOf());
        FlowSnapshot flow = in.flow();
        EdgeEngine.Book book = null;
        if ("OK".equals(flow.quality().get("books5"))) {
            // One-sided or partial observed depth must not be replaced by a modeled fill.
            book = new EdgeEngine.Book(levels(flow.bids()), levels(flow.asks()));
        }
        // Unit contract, 5 bps per side, zero extra latency. A missing book alone selects
        // the explicit 2 bps round-trip liquidity scenario. Real depth replaces that scenario.
        String quality = flow.quality().get("books5");
        boolean unusable = "INVALID".equals(quality) || "TRUNCATED".equals(quality);
        var costs = new EdgeEngine.Costs(5d, 0d, funding(in, PRIMARY), unusable ? null : 2d);
        return new Prediction(f, EDGE.evaluate(f, book, in.reference(), 1d, costs), generatedAt);
    }

    private static List<EdgeEngine.Level> levels(List<Level> levels) {
        return levels.stream().limit(5).map(l -> new EdgeEngine.Level(l.price(), l.size())).toList();
    }

    private static Condition condition(Input in) {
        var flow = in.flow();
        String bucket = "";
        if ("OK".equals(flow.quality().get("ofi")) && "OK".equals(flow.quality().get("cvd"))
                && "OK".equals(flow.quality().get("books5")) && "OK".equals(flow.quality().get("trades"))
                && finite(flow.normalizedOfi()) && Math.abs(flow.normalizedOfi()) <= 1 && finite(flow.cvd())) {
            bucket = flow.normalizedOfi() > 0 && flow.cvd() > 0 ? "BUY"
                    : flow.normalizedOfi() < 0 && flow.cvd() < 0 ? "SELL" : "MIXED";
        }
        return new Condition(in.symbol(), in.regime(), in.programSide(), bucket);
    }

    private static FlowSnapshot visibleFlow(String symbol, Instant at, FlowSnapshot flow) {
        if (flow == null) flow = FlowSnapshot.unavailable(symbol, at, "UNKNOWN", "MISSING");
        if (!symbol.equals(flow.symbol()) || flow.asOf() == null || flow.asOf().isAfter(at)
                || flow.observedAt() != null && !flow.observedAt().isBefore(flow.asOf())
                || flow.receivedAt() != null && !flow.receivedAt().isBefore(flow.asOf())
                || after(flow.observedAt(), flow.receivedAt()) || invalidStamps(flow)) {
            flow = FlowSnapshot.unavailable(symbol, at, flow.venue(), "INVALID_SNAPSHOT");
        } else if (flow.asOf().isBefore(at.minusSeconds(2))) {
            flow = FlowSnapshot.unavailable(symbol, at, flow.venue(), "STALE");
        }
        boolean known = "OK".equals(flow.quality().get(RATE)) && finite(flow.fundingRate())
                && Math.abs(flow.fundingRate()) <= 1 && flow.nextFundingAt() != null
                && flow.nextFundingAt().isAfter(at);
        if (known && !flow.quality().containsKey(ASSUMPTION)) return flow;
        var quality = new HashMap<>(flow.quality());
        if (known) quality.remove(ASSUMPTION);
        else quality.put(ASSUMPTION, ZERO_FUNDING);
        return new FlowSnapshot(symbol, flow.asOf(), flow.observedAt(), flow.receivedAt(), flow.venue(), flow.status(),
                flow.ofi(), flow.normalizedOfi(), flow.multiOfi(), flow.cvd(), flow.ofiZ(), flow.cvdZ(), flow.spreadBps(),
                known ? flow.fundingRate() : null, known ? flow.nextFundingAt() : null, flow.bids(), flow.asks(),
                flow.alerts(), flow.bidDepth(), flow.askDepth(), flow.depthChangePct(), flow.priceChangePct(),
                flow.openInterest(), flow.openInterestChangePct(), quality, flow.observedTimes(), flow.receivedTimes(),
                flow.bookSamples(), flow.tradeSamples());
    }

    private static boolean after(Instant a, Instant b) { return a != null && (b == null || a.isAfter(b)); }

    private static boolean invalidStamps(FlowSnapshot flow) {
        for (String channel : List.of("books5", "trades", "open-interest", RATE)) {
            if ("OK".equals(flow.quality().get(channel))
                    && (flow.observedAt() == null || flow.receivedAt() == null
                    || !flow.observedTimes().containsKey(channel) || !flow.receivedTimes().containsKey(channel)))
                return true;
        }
        for (var entry : flow.receivedTimes().entrySet()) {
            if (after(entry.getValue(), flow.receivedAt())) return true;
        }
        for (var entry : flow.observedTimes().entrySet()) {
            if (after(entry.getValue(), flow.observedAt())
                    || after(entry.getValue(), flow.receivedTimes().get(entry.getKey()))) return true;
        }
        return false;
    }

    /** The rate is the known quote for the next settlement, not the later realized rate. */
    private static double funding(Input in, int minutes) {
        var flow = in.flow();
        if (flow.fundingRate() == null || flow.nextFundingAt().isAfter(in.asOf().plusSeconds(minutes * 60L))) return 0;
        return flow.fundingRate() * 10_000;
    }

    public static ShadowRow row(Input in, Prediction prediction, Ai ai, List<Label> labels) {
        Instant at = in.asOf();
        Instant generated = prediction == null ? null : prediction.generatedAt();
        boolean valid = generated != null && !generated.isBefore(at) && prediction.forecast() != null
                && prediction.edge() != null && (prediction.forecast().trainedThrough() == null
                || prediction.forecast().trainedThrough().isBefore(at));
        // Preserve cost diagnostics, but never expose a mismatched future forecast as an online call.
        if (!valid) prediction = predict(model(), in, null);
        String source = !valid ? "UNAVAILABLE" : timely(at, generated) ? "ONLINE" : "RETROSPECTIVE";
        Result edge = prediction.edge();
        String math = "ONLINE".equals(source) && edge.available() ? edge.direction() : null;
        Ai opinion = checked(ai, at);
        String direction = "VALID".equals(opinion.status()) ? opinion.direction() : null;
        var comparisons = new ArrayList<Comparison>(3);
        for (int minutes : List.of(15, PRIMARY, 60)) {
            Label label = window(labels, minutes);
            comparisons.add(compare(in, edge, math, direction, label));
        }
        return new ShadowRow(in.eventId(), in.decisionId(), in.symbol(), in.stage(), in.programSide(),
                in.regime(), at, generated, "shadow-v2", in.reference() > 0 && Double.isFinite(in.reference())
                ? in.reference() : null, in.flow(), prediction.forecast(), edge, opinion, comparisons, source);
    }

    private static Ai checked(Ai ai, Instant at) {
        if (ai == null) return new Ai("UNAVAILABLE", null, null, null, null);
        if (!"VALID".equals(ai.status()) || timely(at, ai.generatedAt())) return ai;
        String status = ai.generatedAt() == null || ai.generatedAt().isBefore(at) ? "INVALID_TIME" : "LATE";
        return new Ai(status, ai.direction(), ai.stance(), ai.reason(), ai.generatedAt());
    }

    private static boolean timely(Instant at, Instant generatedAt) {
        return generatedAt != null && !generatedAt.isBefore(at) && !generatedAt.isAfter(at.plusSeconds(ONLINE_SECONDS));
    }

    private static Label window(List<Label> labels, int minutes) {
        Label found = null;
        if (labels != null) for (var label : labels) {
            if (label == null || label.minutes() != minutes) continue;
            if (found != null && !found.equals(label)) return new Label(minutes, "CONFLICT", null, null);
            found = label;
        }
        return found == null ? new Label(minutes, "PENDING", null, null) : found;
    }

    static Label trainingLabel(Input input, List<Label> outcomes, Instant learnedAt) {
        Label label = window(outcomes, PRIMARY);
        if (!mature(input, label) || label.availableAt().isAfter(learnedAt)) return null;
        return new Label(PRIMARY, "AVAILABLE", learnedAt, label.moveBps());
    }

    private static boolean mature(Input in, Label label) {
        return "AVAILABLE".equals(label.status()) && label.availableAt() != null
                && !label.availableAt().isBefore(in.asOf().plusSeconds(label.minutes() * 60L))
                && finite(label.moveBps()) && label.moveBps() >= -10_000;
    }

    private static Comparison compare(Input in, Result edge, String math, String ai, Label label) {
        if (!mature(in, label)) {
            String status = "AVAILABLE".equals(label.status()) || label.status() == null ? "INVALID" : label.status();
            return new Comparison(label.minutes(), status, label.availableAt(), null, null, null, null, null, null, null);
        }
        double move = label.moveBps();
        double settlement = funding(in, label.minutes());
        Double buy = outcome(move, edge.longSide(), settlement);
        Double sell = outcome(-move, edge.shortSide(), -settlement);
        return new Comparison(label.minutes(), label.status(), label.availableAt(), move, buy, sell, 0d,
                value(in.programSide(), buy, sell), value(math, buy, sell), value(ai, buy, sell));
    }

    private static Double outcome(double move, EdgeEngine.Side side, double settlement) {
        if (!finite(side.totalCostBps()) || !finite(side.fundingBps())) return null;
        double cost = side.totalCostBps() - side.fundingBps() + settlement;
        double result = move - cost;
        if (!Double.isFinite(result)) return null;
        // Removing the 30-minute carry for another window can leave a rounding residue.
        // Such a residue is neither a missed gain nor an avoided loss.
        double scale = Math.max(Math.abs(move), Math.max(Math.abs(side.totalCostBps()), Math.abs(settlement)));
        return Math.abs(result) <= 8 * Math.ulp(scale) ? 0d : result;
    }

    private static Double value(String direction, Double buy, Double sell) {
        if ("LONG".equals(direction)) return buy;
        if ("SHORT".equals(direction)) return sell;
        if ("FLAT".equals(direction)) return 0d;
        return null;
    }

    /** Program, math and AI means share the same event IDs, always for the primary horizon. */
    public static Summary summary(List<ShadowRow> rows) {
        int scored = 0, math = 0, ai = 0, disagree = 0, paired = 0, rejected = 0, avoided = 0, missed = 0;
        double programSum = 0, mathSum = 0, aiSum = 0;
        var seen = new HashSet<Long>();
        for (var row : rows) {
            if (row == null || !seen.add(row.eventId())) continue;
            boolean rejection = "REJECTED".equals(row.stage());
            if (rejection) rejected++;
            Ai opinion = checked(row.ai(), row.asOf());
            boolean validAi = "VALID".equals(opinion.status());
            if (validAi && opposite(row.programSide(), opinion.direction())) disagree++;
            for (var score : row.comparisons()) {
                if (score.minutes() != PRIMARY || !"AVAILABLE".equals(score.status())) continue;
                boolean hasProgram = finite(score.programBps());
                boolean hasMath = "ONLINE".equals(row.source()) && timely(row.asOf(), row.generatedAt())
                        && finite(score.mathBps());
                boolean hasAi = validAi && finite(score.aiBps());
                if (hasProgram) {
                    scored++;
                    if (rejection && score.programBps() < 0) avoided++;
                    if (rejection && score.programBps() > 0) missed++;
                }
                if (hasMath) math++;
                if (hasAi) ai++;
                if (hasProgram && hasMath && hasAi) {
                    paired++;
                    programSum += score.programBps();
                    mathSum += score.mathBps();
                    aiSum += score.aiBps();
                }
                break;
            }
        }
        return new Summary(seen.size(), scored, math, ai, disagree, paired, mean(programSum, paired),
                mean(mathSum, paired), mean(aiSum, paired), rejected, avoided, missed);
    }

    private static boolean opposite(String a, String b) {
        return "LONG".equals(a) && "SHORT".equals(b) || "SHORT".equals(a) && "LONG".equals(b);
    }

    private static Double mean(double sum, int n) { return n == 0 || !Double.isFinite(sum) ? null : sum / n; }
    private static boolean finite(Double x) { return x != null && Double.isFinite(x); }
    private static String upper(String s) { return s == null ? "" : s.strip().toUpperCase(Locale.ROOT); }
}

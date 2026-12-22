package com.example.quant.research.shadow.math;

import com.example.quant.research.shadow.math.ProbabilityEngine.Distribution;
import com.example.quant.research.shadow.math.ProbabilityEngine.Forecast;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Stateless counterfactual arithmetic. All monetary effects are in basis points of the
 * same reference notional, with size in contracts. The opposite book sweep models a
 * hypothetical unwind at today's liquidity. It does not claim a future execution price.
 */
public final class EdgeEngine {
    private static final int DEPTH = 5;
    private static final MathContext PRECISION = MathContext.DECIMAL128;
    private static final String UNAVAILABLE = "UNAVAILABLE";

    public record Level(double price, double size) {}
    public record Book(List<Level> bids, List<Level> asks) {
        public Book {
            bids = levels(bids);
            asks = levels(asks);
        }
        private static List<Level> levels(List<Level> source) {
            if (source == null || source.isEmpty()) return List.of();
            // A null level in the sweep is invalid, never a license to skip to the next level.
            return Collections.unmodifiableList(new ArrayList<>(source.subList(0, Math.min(source.size(), DEPTH))));
        }
    }

    /**
     * Positive funding is paid by longs over the entire holding horizon. Zero must be explicit.
     * modeledRoundTripBps replaces the entire spread + depth impact only when no book is supplied.
     */
    public record Costs(Double feeBpsPerSide, Double latencyBpsPerSide, Double fundingBps,
                        Double modeledRoundTripBps) {}
    public record Fill(String status, double requested, double filled, Double averagePrice,
                       Double impactBps, int levels) {}
    public record Side(String side, Double grossEvBps, Double feesBps, Double spreadBps,
                       Double impactBps, Double latencyBps, Double fundingBps, Double totalCostBps,
                       Double netEvBps, Double winBps, Double lossBps, Double kelly) {}
    public record Stress(String scenario, Double longNetEvBps, Double shortNetEvBps, String direction) {}
    public record Result(String direction, String source, Fill buy, Fill sell, Side longSide, Side shortSide,
                         List<Stress> stress, List<String> missing) {
        public Result {
            stress = List.copyOf(stress);
            missing = List.copyOf(missing);
        }
        public boolean available() { return !UNAVAILABLE.equals(direction) && missing.isEmpty(); }
        public String reason() { return missing.isEmpty() ? null : missing.get(0); }
    }

    public Result evaluate(Forecast forecast, Book book, double referencePrice, double targetContracts, Costs costs) {
        var gaps = new ArrayList<String>();
        if (!positive(referencePrice)) gaps.add("INVALID_REFERENCE_PRICE");
        if (!positive(targetContracts)) gaps.add("INVALID_TARGET_CONTRACTS");
        if (costs == null) costs = new Costs(null, null, null, null);
        Double fees = bothSides(costs.feeBpsPerSide(), "FEES", gaps);
        Double latency = bothSides(costs.latencyBpsPerSide(), "LATENCY", gaps);
        Double funding = costs.fundingBps();
        if (funding == null) gaps.add("MISSING_FUNDING");
        else if (!Double.isFinite(funding)) {
            gaps.add("INVALID_FUNDING");
            funding = null;
        }
        var quote = quote(book, referencePrice, targetContracts, costs.modeledRoundTripBps(), false);
        if (!quote.complete()) {
            if (book == null) gaps.add(costs.modeledRoundTripBps() == null ? "MISSING_BOOK" : "INVALID_MODELED_COST");
            else {
                if (!"FULL".equals(quote.buy.status())) gaps.add("BUY_" + quote.buy.status());
                if (!"FULL".equals(quote.sell.status())) gaps.add("SELL_" + quote.sell.status());
                if ("FULL".equals(quote.buy.status()) && "FULL".equals(quote.sell.status())) gaps.add("INVALID_COST");
            }
        }

        // A missing or uncalibrated forecast never suppresses independent fill and cost diagnostics.
        if (forecast == null) gaps.add("MISSING_FORECAST");
        else if (!forecast.available()) {
            if (forecast.missing().isEmpty()) gaps.add(forecast.reason());
            else gaps.addAll(forecast.missing());
        }
        var longSide = side(true, forecast, quote, fees, latency, funding);
        var shortSide = side(false, forecast, quote, fees, latency, funding);
        String direction = choose(longSide.netEvBps(), shortSide.netEvBps());
        if (UNAVAILABLE.equals(direction) && gaps.isEmpty()) gaps.add("NON_FINITE_RESULT");
        List<Stress> stress = List.of();
        if (gaps.isEmpty()) {
            stress = stress(book, referencePrice, targetContracts, quote, longSide.grossEvBps(), fees, latency, funding);
        }
        return new Result(gaps.isEmpty() ? direction : UNAVAILABLE, quote.source, quote.buy, quote.sell,
                longSide, shortSide, stress, gaps);
    }

    private record Quote(String source, Fill buy, Fill sell, Double spread, Double impact, Double liquidity) {
        boolean complete() { return liquidity != null; }
    }

    private static Quote quote(Book book, double reference, double target, Double modeled, boolean half) {
        if (!positive(reference) || !positive(target)) return unavailable("NONE", "INVALID", target);
        if (book == null) {
            if (modeled == null) return unavailable("NONE", "MISSING", target);
            if (!Double.isFinite(modeled) || modeled < 0) return unavailable("NONE", "INVALID", target);
            Fill noFill = empty("MODELED", target);
            return new Quote("MODELED", noFill, noFill, null, null, modeled);
        }
        Fill buy = sweep(book.asks(), reference, target, true, half);
        Fill sell = sweep(book.bids(), reference, target, false, half);
        if (buy.averagePrice() == null || sell.averagePrice() == null)
            return new Quote("BOOK", buy, sell, null, null, null);
        double ask = book.asks().get(0).price();
        double bid = book.bids().get(0).price();
        if (ask <= bid) return unavailable("BOOK", "INVALID", target);
        Double spread = finite(BigDecimal.valueOf(ask).subtract(BigDecimal.valueOf(bid))
                .movePointRight(4).divide(BigDecimal.valueOf(reference), PRECISION).doubleValue());
        if (!"FULL".equals(buy.status()) || !"FULL".equals(sell.status()))
            return new Quote("BOOK", buy, sell, spread, null, null);
        Double impact = finite(buy.impactBps() + sell.impactBps());
        Double liquidity = spread == null || impact == null ? null : finite(spread + impact);
        return new Quote("BOOK", buy, sell, spread, impact, liquidity);
    }

    private static Quote unavailable(String source, String status, double target) {
        var fill = empty(status, target);
        return new Quote(source, fill, fill, null, null, null);
    }

    private static Fill empty(String status, double target) {
        return new Fill(status, positive(target) ? target : 0, 0, null, null, 0);
    }

    private static Fill sweep(List<Level> levels, double reference, double target, boolean buy, boolean half) {
        if (levels.isEmpty()) return empty("MISSING", target);
        BigDecimal requested = BigDecimal.valueOf(target);
        BigDecimal remaining = requested;
        BigDecimal notional = BigDecimal.ZERO;
        double previous = 0;
        int used = 0;
        for (var level : levels) {
            if (level == null || !positive(level.size()) || !positive(level.price())
                    || previous > 0 && (buy ? level.price() <= previous : level.price() >= previous))
                return empty("INVALID", target);
            previous = level.price();
            if (remaining.signum() == 0) continue;
            BigDecimal size = BigDecimal.valueOf(level.size());
            if (half) size = size.multiply(BigDecimal.valueOf(0.5));
            BigDecimal take = remaining.min(size);
            notional = notional.add(take.multiply(BigDecimal.valueOf(level.price())));
            remaining = remaining.subtract(take);
            used++;
        }
        BigDecimal filled = requested.subtract(remaining);
        double vwap = notional.divide(filled, PRECISION).doubleValue();
        // Anchor impact at the same-side best quote, never at mid. The spread is charged once.
        BigDecimal best = BigDecimal.valueOf(levels.get(0).price());
        double impact = notional.subtract(best.multiply(filled)).abs().movePointRight(4)
                .divide(filled.multiply(BigDecimal.valueOf(reference)), PRECISION).doubleValue();
        if (!positive(vwap) || !Double.isFinite(impact)) return empty("INVALID", target);
        return new Fill(remaining.signum() == 0 ? "FULL" : "PARTIAL", target,
                filled.doubleValue(), vwap, impact, used);
    }

    private static Double bothSides(Double rate, String label, List<String> gaps) {
        if (rate == null) gaps.add("MISSING_" + label);
        else if (rate < 0 || !Double.isFinite(rate * 2)) gaps.add("INVALID_" + label);
        else return rate * 2;
        return null;
    }

    private static Side side(boolean isLong, Forecast forecast, Quote quote, Double fees,
                             Double latency, Double funding) {
        Double carry = funding;
        if (!isLong && funding != null) carry = -funding;
        Double total = fees == null || latency == null || carry == null || !quote.complete() ? null
                : finite(sum(quote.liquidity + fees + latency, carry));
        Double gross = null, net = null, win = null, loss = null, kelly = null;
        if (forecast != null && forecast.available()) {
            Distribution p = forecast.calibrated();
            double gain = isLong ? forecast.meanUpBps() : -forecast.meanDownBps();
            double decline = isLong ? forecast.meanDownBps() : -forecast.meanUpBps();
            double pWin = isLong ? p.pUp() : p.pDown();
            double pLoss = isLong ? p.pDown() : p.pUp();
            // Keep exact decimal inputs through cancellation. A break-even expectancy
            // must not become a long or short solely from binary multiply/subtract noise.
            double expected = BigDecimal.valueOf(pWin).multiply(BigDecimal.valueOf(gain))
                    .add(BigDecimal.valueOf(pLoss).multiply(BigDecimal.valueOf(decline))).doubleValue();
            gross = finite(roundCancellation(expected, pWin * gain, pLoss * decline));
            if (total != null && gross != null) {
                win = finite(gain - total);
                loss = finite(decline - total);
                if (win != null && loss != null) {
                    net = finite(sum(gross, -total));
                    if (net != null) kelly = kelly(pWin, pLoss, p.pFlat(), win, loss, -total, net);
                }
            }
        }
        return new Side(isLong ? "LONG" : "SHORT", gross, fees, quote.spread, quote.impact,
                latency, carry, total, net, win, loss, kelly);
    }

    /**
     * Descriptive fraction of capital at risk, never an order size. Normalize by the
     * adverse payoff and maximize expected log growth over [0,1] including the flat-state
     * cost. The derivative is monotone. No loss state means the risk scale is undefined.
     */
    private static Double kelly(double pWin, double pLoss, double pFlat, double win,
                                double loss, double flat, double net) {
        if (net <= 0) return 0d;
        if (loss >= 0 || pLoss <= 0) return null;
        double gain = win / -loss, steady = flat / -loss;
        if (!Double.isFinite(gain) || !Double.isFinite(steady)) return null;
        double low = 0, high = 1;
        for (int i = 0; i < 48; i++) {
            double f = (low + high) / 2;
            double slope = pWin * gain / (1 + f * gain) - pLoss / (1 - f)
                    + pFlat * steady / (1 + f * steady);
            if (slope > 0) low = f;
            else high = f;
        }
        return (low + high) / 2;
    }

    private static List<Stress> stress(Book book, double reference, double target, Quote quote,
                                       double gross, double fees, double latency, double funding) {
        var cases = new ArrayList<Stress>();
        cases.add(scenario("FEES_X2", gross, quote.liquidity + 2 * fees + latency, funding));
        cases.add(scenario("LATENCY_X2", gross, quote.liquidity + fees + 2 * latency, funding));
        cases.add(scenario("FUNDING_REVERSED", gross, quote.liquidity + fees + latency, -funding));
        cases.add(scenario("LIQUIDITY_COST_X2", gross, 2 * quote.liquidity + fees + latency, funding));
        if (book != null) {
            var thinner = quote(book, reference, target, null, true);
            cases.add(thinner.complete() ? scenario("HALF_DEPTH", gross, thinner.liquidity + fees + latency, funding)
                    : new Stress("HALF_DEPTH", null, null, UNAVAILABLE));
        }
        return cases;
    }

    private static Stress scenario(String name, double gross, double commonCost, double funding) {
        Double buy = finite(sum(gross, -sum(commonCost, funding)));
        Double sell = finite(sum(-gross, -sum(commonCost, -funding)));
        return new Stress(name, buy, sell, choose(buy, sell));
    }

    private static double sum(double a, double b) {
        return roundCancellation(a + b, a, b);
    }

    // Equal and opposite terms can differ by a few ulps after computing frequencies,
    // VWAP and component costs. Compare at the scale of those terms, not the remainder.
    private static double roundCancellation(double result, double a, double b) {
        if (!Double.isFinite(result) || Math.signum(a) == Math.signum(b)) return result;
        double tolerance = 8 * Math.ulp(Math.max(Math.abs(a), Math.abs(b)));
        return Math.abs(result) <= tolerance ? 0d : result;
    }

    private static String choose(Double buy, Double sell) {
        if (buy == null || sell == null) return UNAVAILABLE;
        if (buy > sell && buy > 0) return "LONG";
        if (sell > buy && sell > 0) return "SHORT";
        return "FLAT";
    }

    private static Double finite(double x) { return Double.isFinite(x) ? x : null; }
    private static boolean positive(double x) { return Double.isFinite(x) && x > 0; }
}

package com.example.quant.research.shadow.math;

import com.example.quant.research.shadow.math.EdgeEngine.Book;
import com.example.quant.research.shadow.math.EdgeEngine.Costs;
import com.example.quant.research.shadow.math.EdgeEngine.Level;
import com.example.quant.research.shadow.math.ProbabilityEngine.Distribution;
import com.example.quant.research.shadow.math.ProbabilityEngine.Forecast;
import com.example.quant.research.shadow.math.ProbabilityEngine.Interval;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class EdgeEngineTest {
    private static final Costs COSTS = new Costs(1d, 2d, 3d, null);
    private static final Book BOOK = new Book(
            List.of(new Level(9999,1), new Level(9997,3)),
            List.of(new Level(10001,2), new Level(10005,2)));
    private static Forecast forecast(double up, double down) {
        var p = new Distribution(up,down,1d-(up+down));
        return new Forecast(p,p,100,80d,-60d,"SYMBOL",Instant.EPOCH,List.of(),null,null,
                new Interval(0,1),new Interval(0,1),List.of());
    }
    private final EdgeEngine engine = new EdgeEngine();

    @Test void integratesBothSidesWithSpreadAndPriceImpactExactlyOnce() {
        var result = engine.evaluate(forecast(.8,.1), BOOK, 10000, 4, COSTS);
        var buy = result.buy();
        assertThat(buy.status()).isEqualTo("FULL");
        assertThat(buy.averagePrice()).isEqualTo(10003d);
        assertThat(buy.levels()).isEqualTo(2);
        assertThat(result.sell().averagePrice()).isEqualTo(9997.5);
        assertThat(result.buy().impactBps()).isEqualTo(2d);
        assertThat(result.sell().impactBps()).isEqualTo(1.5);
        var side = result.longSide();
        assertThat(side.spreadBps()).isEqualTo(2d);
        assertThat(side.impactBps()).isEqualTo(3.5);
        assertThat(side.feesBps()).isEqualTo(2d);
        assertThat(side.latencyBps()).isEqualTo(4d);
        assertThat(side.totalCostBps()).isEqualTo(14.5);
        assertThat(side.grossEvBps()).isCloseTo(58d,within(1e-10));
        assertThat(side.netEvBps()).isCloseTo(43.5,within(1e-10));
        assertThat(side.winBps()).isEqualTo(65.5);
        assertThat(side.lossBps()).isEqualTo(-74.5);
        assertThat(side.kelly()).isBetween(0d,1d);
        assertThat(result.shortSide().fundingBps()).isEqualTo(-3d);
        assertThat(result.shortSide().totalCostBps()).isEqualTo(8.5);
        assertThat(result.shortSide().netEvBps()).isCloseTo(-66.5,within(1e-10));
        assertThat(result.shortSide().kelly()).isZero();
        assertThat(result.direction()).isEqualTo("LONG");
        assertThat(result.reason()).isNull();
        assertThat(result.stress()).anyMatch(s -> s.direction().equals("UNAVAILABLE"));
    }

    @Test void expectedValueAndStressUseCalibratedProbabilitiesEvenWhenRawFavoursTheOppositeSide() {
        var f = new Forecast(new Distribution(.9,.1,0),new Distribution(.1,.8,.1),
                100,80d,-60d,"SYMBOL",Instant.EPOCH,List.of(),null,null,
                new Interval(0,1),new Interval(0,1),List.of());
        var result = engine.evaluate(f,BOOK,10000,2,COSTS);
        // At size two, round-trip liquidity is spread 2 + impact 1. At half depth it is 5.5.
        assertThat(result.direction()).isEqualTo("SHORT");
        assertThat(result.longSide().grossEvBps()).isEqualTo(-40d);
        assertThat(result.shortSide().grossEvBps()).isEqualTo(40d);
        assertThat(result.shortSide().netEvBps()).isEqualTo(34d);
        assertThat(result.stress()).extracting(EdgeEngine.Stress::shortNetEvBps)
                .containsExactly(32d,30d,28d,31d,31.5);
        assertThat(result.stress()).allMatch(s -> "SHORT".equals(s.direction()));
        assertThat(result.shortSide().kelly()).isGreaterThan(0d);
    }

    @Test void reportsPartialFillsAndNeverSweepsBeyondFifthLevel() {
        var asks = new ArrayList<Level>();
        for (int i=1; i<=6; i++) asks.add(new Level(10000+i,1));
        var book = new Book(List.of(new Level(9999,8)),asks);
        asks.clear();
        var result = engine.evaluate(forecast(.8,.1),book,10000,6,COSTS);
        assertThat(result.buy().status()).isEqualTo("PARTIAL");
        assertThat(result.buy().levels()).isEqualTo(5);
        assertThat(result.buy().filled()).isEqualTo(5);
        assertThat(result.buy().averagePrice()).isEqualTo(10003);
        assertThat(result.sell().status()).isEqualTo("FULL");
        assertThat(result.available()).isFalse();
        assertThat(result.longSide().netEvBps()).isNull();
        assertThat(result.shortSide().netEvBps()).isNull();
        assertThat(result.direction()).isEqualTo("UNAVAILABLE");
    }

    @Test void noPredictionStillGivesExecutionCostsAndMissingCostsNeverBecomeZero() {
        var costsOnly = engine.evaluate(null, BOOK, 10000,4,COSTS);
        assertThat(costsOnly.reason()).isNotBlank();
        assertThat(costsOnly.longSide().totalCostBps()).isEqualTo(14.5);
        assertThat(costsOnly.longSide().netEvBps()).isNull();
        assertThat(costsOnly.buy().status()).isEqualTo("FULL");
        var noRate = engine.evaluate(forecast(.8,.1), BOOK,10000,4,new Costs(1d,2d,null,null));
        assertThat(noRate.longSide().fundingBps()).isNull();
        assertThat(noRate.longSide().spreadBps()).isEqualTo(2);
        assertThat(noRate.longSide().totalCostBps()).isNull();
        assertThat(noRate.available()).isFalse();
        var noBook = engine.evaluate(forecast(.8,.1),null,10000,2,COSTS);
        assertThat(noBook.source()).isEqualTo("NONE");
        assertThat(noBook.buy().status()).isEqualTo("MISSING");
        assertThat(noBook.longSide().totalCostBps()).isNull();
        assertThat(noBook.available()).isFalse();
    }

    @Test void historicalCostsMustBeExplicitAndCannotOverrideAnInvalidOrIncompleteBook() {
        var estimate = new Costs(1d,2d,-3d,4d);
        var model = engine.evaluate(forecast(.1,.8),null,10000,4,estimate);
        assertThat(model.source()).isEqualTo("MODELED");
        assertThat(model.sell().status()).isEqualTo("MODELED");
        assertThat(model.sell().averagePrice()).isNull();
        assertThat(model.longSide().totalCostBps()).isEqualTo(7d);
        assertThat(model.shortSide().totalCostBps()).isEqualTo(13d);
        assertThat(model.direction()).isEqualTo("SHORT");
        assertThat(model.shortSide().netEvBps()).isCloseTo(27d,within(1e-10));
        // At equal odds the asymmetrical 80/-60 payoffs still earn 10 bps before costs.
        // A 3 bps funding credit takes full-book costs from 11.5 down to 8.5 bps.
        var credited = engine.evaluate(forecast(.5,.5),BOOK,10000,4,estimate);
        assertThat(credited.longSide().netEvBps()).isEqualTo(1.5);
        assertThat(credited.direction()).isEqualTo("LONG");
        var paid = engine.evaluate(forecast(.5,.5),BOOK,10000,4,COSTS);
        assertThat(paid.longSide().netEvBps()).isEqualTo(-4.5);
        assertThat(paid.direction()).isEqualTo("FLAT");
        for (var bad : List.of(new Book(BOOK.asks(),BOOK.bids()),
                new Book(BOOK.bids(),List.of(new Level(10001,Double.NaN))),
                new Book(BOOK.bids(),List.of(new Level(10002,1),new Level(10001,1))),
                new Book(BOOK.bids(),List.of()),new Book(BOOK.bids(),null))) {
            var result = engine.evaluate(forecast(.8,.1),bad,10000,4,estimate);
            assertThat(result.available()).isFalse();
            assertThat(result.longSide().netEvBps()).isNull();
        }
    }

    @Test void exactBreakEvenCannotProduceDirectionOrKellyFromFloatingPointNoise() {
        // 44% * 80 - 56% * 60 = 1.6 bps exactly.
        var result = engine.evaluate(forecast(.44,.56),null,10000,1,new Costs(0d,0d,0d,1.6));
        assertThat(result.direction()).isEqualTo("FLAT");
        assertThat(result.longSide().netEvBps()).isZero();
        assertThat(result.longSide().kelly()).isZero();
        assertThat(result.stress()).allMatch(s -> "FLAT".equals(s.direction()));
    }

    @Test void roundingOfFractionalProbabilitiesOrOffsettingFundingDoesNotCreateAnEdge() {
        var p = new Distribution(1d / 30,29d / 30,0);
        var f = new Forecast(p,p,90,29d,-1d,"SYMBOL",Instant.EPOCH,List.of(),null,null,
                new Interval(0,1),new Interval(0,1),List.of());
        var exact = engine.evaluate(f,null,10000,1,new Costs(0d,0d,0d,0d));
        assertThat(exact.direction()).isEqualTo("FLAT");
        assertThat(exact.longSide().grossEvBps()).isZero();
        assertThat(exact.stress()).allMatch(s -> "FLAT".equals(s.direction()));
        var fair = new Distribution(.5,.5,0);
        f = new Forecast(fair,fair,90,40d,-40d,"SYMBOL",Instant.EPOCH,List.of(),null,null,
                new Interval(0,1),new Interval(0,1),List.of());
        // 0.6 bps of liquidity and two fees of 0.15 bps offset a 0.9 bps credit.
        var credit = engine.evaluate(f,null,10000,1,new Costs(.15,0d,-.9,.6));
        assertThat(credit.longSide().totalCostBps()).isZero();
        assertThat(credit.direction()).isEqualTo("FLAT");
        assertThat(credit.stress()).allMatch(s -> "FLAT".equals(s.direction()));
    }

    @Test void fractionalContractsAndExactBinaryKelly() {
        var book = new Book(List.of(new Level(9999,0.3)),List.of(new Level(10001,0.1),new Level(10003,0.2)));
        assertThat(engine.evaluate(null,book,10000,.3,COSTS).buy().status()).isEqualTo("FULL");
        var result = engine.evaluate(forecast(.6,.4),null,10000,1,new Costs(0d,0d,0d,0d));
        assertThat(result.longSide().kelly()).isCloseTo(.6-.4*60/80,within(1e-10));
        assertThat(engine.evaluate(forecast(.6,.4),BOOK,Double.NaN,1,COSTS).available()).isFalse();
        assertThat(engine.evaluate(forecast(.6,.4),BOOK,10000,0,COSTS).available()).isFalse();
        assertThat(engine.evaluate(forecast(.6,.4),BOOK,10000,1,new Costs(-1d,1d,2d,null)).available()).isFalse();
    }
}

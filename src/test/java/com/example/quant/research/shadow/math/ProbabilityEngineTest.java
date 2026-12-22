package com.example.quant.research.shadow.math;

import com.example.quant.research.shadow.math.ProbabilityEngine.Condition;
import com.example.quant.research.shadow.math.ProbabilityEngine.Forecast;
import com.example.quant.research.shadow.math.ProbabilityEngine.Observation;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ProbabilityEngineTest {
    private static final Instant T = Instant.parse("2026-12-22T00:00:00Z");
    private static final Condition BTC = new Condition("BTC-USDT-SWAP", "TREND", "LONG", "BUY");
    private static Instant at(int index) { return T.plusSeconds(60L * index); }
    private static Observation point(int i, double bps) {
        return new Observation(BTC, at(i), at(i+30), bps);
    }

    @Test void strictVisibilityMaturityOrderAndIdentityArePerSymbol() {
        var engine = new ProbabilityEngine();
        assertThat(engine.observe(new Observation(BTC,T,at(30).minusNanos(1),44))).isFalse();
        assertThat(engine.observe(point(0,Double.NaN))).isFalse();
        assertThat(engine.observe(point(0,-10001))).isFalse();
        assertThat(engine.observe(point(0,25))).isTrue();
        assertThat(engine.forecast(BTC,at(30)).samples()).isZero();
        assertThat(engine.forecast(BTC,at(30).plusNanos(1)).raw().pUp()).isOne();
        var alias = new Condition(" btc-usdt-swap ","range","short","sell");
        assertThat(engine.observe(new Observation(alias,T,at(31),-35))).isFalse();
        assertThat(engine.observe(new Observation(BTC,at(2),at(38),-20))).isTrue();
        assertThat(engine.observe(new Observation(BTC,at(1),at(40),-10))).isFalse();
        assertThat(engine.observe(point(3,-21))).isFalse();
        assertThat(engine.observe(new Observation(BTC,at(4),at(38),0))).isTrue();
        assertThat(engine.forecast(BTC,at(38)).samples()).isOne();
        var early = engine.forecast(BTC,at(39));
        assertThat(early.samples()).isEqualTo(3);
        assertThat(early.raw().pFlat()).isCloseTo(1d/3,within(1e-14));
        assertThat(early.meanDownBps()).isEqualTo(-20d);
        assertThat(early.trainedThrough()).isEqualTo(at(38));
        assertThat(early.available()).isFalse();
        assertThat(early.reason()).isNotEmpty();
        assertThat(early.brier()).isNull();
        var eth = new Condition("ETH-USDT-SWAP","TREND","LONG","BUY");
        assertThat(engine.forecast(eth,at(100)).raw()).isNull();
        assertThat(engine.observe(new Observation(eth,T,at(30),5))).isTrue();
        assertThat(engine.forecast(eth,at(100)).samples()).isOne();
    }

    @Test void calibrationAndErrorUseOnlyForecastsMadeBeforeThoseOutcomesWereKnown() {
        var engine = new ProbabilityEngine(30);
        // A batch delivered together can be trained once. None of its labels can predict a peer.
        for (int i=0; i<60; i++)
            assertThat(engine.observe(new Observation(BTC,at(i),at(90),i%2==0 ? 30 : -10))).isTrue();
        var first = engine.forecast(BTC,at(91));
        assertThat(first.samples()).isEqualTo(60);
        assertThat(first.calibrated()).isNull();
        assertThat(first.brier()).isNull();
        for (int i=91; i<121; i++) engine.observe(new Observation(BTC,at(i),at(160),i%2==0 ? 30 : -10));
        var prior = engine.forecast(BTC,at(161));
        assertThat(prior.available()).isTrue();
        assertThat(prior.calibrated().pUp()).isEqualTo(0.5);
        assertThat(prior.brier()).isNull();
        assertThat(engine.observe(point(161,-45))).isTrue();
        assertThat(engine.forecast(BTC,at(191))).isEqualTo(prior);
        var scored = engine.forecast(BTC,at(192));
        assertThat(scored.brier()).isEqualTo(0.5);
        assertThat(scored.ece()).isEqualTo(0.5);
        assertThat(scored.reliability()).hasSize(10);
        assertThat(scored.reliability().stream().mapToInt(bin -> bin.samples()).sum()).isOne();
        assertThat(scored.upInterval().low()).isLessThan(scored.raw().pUp());
        assertThat(scored.upInterval().high()).isGreaterThan(scored.raw().pUp());
        assertThatThrownBy(() -> scored.reliability().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> prior.missing().add("mutate")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void frozenPredictionsCorrectTheRawBucketAndScoreTheNextOutcomeOnlyAfterReceipt() {
        var engine = new ProbabilityEngine();
        for (int i=0; i<400; i++)
            assertThat(engine.observe(new Observation(BTC,at(i),at(430),i%2==0 ? 40 : -40))).isTrue();
        // The next 30 signals all see 50% up. Their realized up rate is 24/30.
        for (int i=431; i<461; i++)
            assertThat(engine.observe(new Observation(BTC,at(i),at(500),i<455 ? 40 : -40))).isTrue();
        var next = engine.forecast(BTC,at(501));
        double raw = 224d / 430;
        double adjusted = (24 + 20 * raw) / 50;
        assertThat(next.raw().pUp()).isEqualTo(raw);
        assertThat(next.calibrated().pUp()).isCloseTo(adjusted,within(1e-14));
        assertThat(next.calibrated().pDown()).isCloseTo(1 - adjusted,within(1e-14));
        assertThat(next.brier()).isNull();
        assertThat(engine.observe(point(501,0))).isTrue();
        assertThat(engine.forecast(BTC,at(531))).isEqualTo(next);
        var scored = engine.forecast(BTC,at(532));
        assertThat(scored.brier()).isCloseTo(adjusted * adjusted + (1 - adjusted) * (1 - adjusted) + 1,
                within(1e-14));
        assertThat(scored.ece()).isCloseTo(adjusted,within(1e-14));
        assertThat(scored.reliability().get(6).samples()).isOne();
        assertThat(scored.reliability().get(6).observed()).isZero();
    }

    @Test void chronologicalAndRetrospectiveForecastsMatchWithUnevenReceiptTimes() {
        var engine = new ProbabilityEngine();
        Forecast frozen = null;
        for (int i=0; i<1300; i++) {
            if (i==1000) frozen = engine.forecast(BTC,at(1029).plusSeconds(15));
            var obs = new Observation(BTC,at(i),at(i+30).plusSeconds(i%9),List.of(24d,-15d,0d).get(i%3));
            assertThat(engine.observe(obs)).isTrue();
        }
        assertThat(engine.forecast(BTC,at(1029).plusSeconds(15))).isEqualTo(frozen);
        var forecast = engine.forecast(BTC,at(1400));
        assertThat(forecast.samples()).isEqualTo(512);
        assertThat(forecast.meanUpBps()).isEqualTo(24d);
        assertThat(forecast.meanDownBps()).isEqualTo(-15d);
        assertThat(forecast.reliability().stream().mapToInt(b -> b.samples()).sum()).isEqualTo(512);
        assertThat(forecast.brier()).isBetween(0d,2d);
        assertThat(forecast.ece()).isBetween(0d,1d);
        assertThat(engine.forecast(BTC,at(400)).available()).isFalse();
        assertThat(engine.forecast(BTC,at(400)).reason()).isEqualTo("HISTORY_EXPIRED");
    }

    @Test void neverBorrowReturnsFromAnotherSymbolAndFallbackIsReported() {
        var engine = new ProbabilityEngine(15);
        for (int i=0; i<200; i++)
            assertThat(engine.observe(new Observation(BTC,at(i),at(i+15),i%2==0?11:-9))).isTrue();
        var otherFlow = new Condition(BTC.symbol(),"TREND","LONG","SELL");
        var otherRegime = new Condition(BTC.symbol(),"RANGE","SHORT","SELL");
        assertThat(engine.forecast(BTC,at(300)).group()).isEqualTo("SYMBOL_REGIME_SIDE_FLOW");
        assertThat(engine.forecast(otherFlow,at(300)).group()).isEqualTo("SYMBOL_REGIME_SIDE");
        assertThat(engine.forecast(otherRegime,at(300)).group()).isEqualTo("SYMBOL");
        assertThat(engine.forecast(BTC,at(300)).available()).isTrue();
        assertThat(new ProbabilityEngine(60).observe(point(0,2))).isFalse();
        assertThatThrownBy(() -> new ProbabilityEngine(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void appendCannotChangeAPastPrefixEvenWhenTheLastPartialBlockBecomesFull() {
        var engine = new ProbabilityEngine();
        for (int i=0; i<245; i++) engine.observe(point(i,(i%3==0 ? -0.137 : 1.189) * (i+1)));
        var cutoff = at(275);
        var frozen = engine.forecast(BTC,cutoff);
        for (int i=245; i<300; i++) engine.observe(point(i,20_000));
        assertThat(engine.forecast(BTC,cutoff)).isEqualTo(frozen);
    }

    @Test void zeroAndOneSidedSamplesNeverInventOppositePayoffMagnitudes() {
        var engine = new ProbabilityEngine();
        assertThat(engine.observe(null)).isFalse();
        assertThat(engine.forecast(null,T).available()).isFalse();
        for (int i=0; i<300; i++) engine.observe(point(i,0));
        var f = engine.forecast(BTC,at(400));
        assertThat(f.calibrated().pFlat()).isOne();
        assertThat(f.brier()).isZero();
        assertThat(f.ece()).isZero();
        assertThat(f.available()).isFalse();
        assertThat(f.missing()).contains("NO_UP_RETURNS", "NO_DOWN_RETURNS");
        assertThat(f.meanUpBps()).isNull();
        assertThat(f.meanDownBps()).isNull();
    }
}

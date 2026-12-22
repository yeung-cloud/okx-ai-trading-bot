package com.example.quant.research.shadow;

import com.example.quant.research.shadow.ShadowAnalysis.Ai;
import com.example.quant.research.shadow.ShadowAnalysis.Input;
import com.example.quant.research.shadow.ShadowAnalysis.Label;
import com.example.quant.research.shadow.flow.FlowSnapshot;
import com.example.quant.research.shadow.flow.Level;
import com.example.quant.research.shadow.math.ProbabilityEngine;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static com.example.quant.research.shadow.ShadowAnalysis.*;
import static org.assertj.core.api.Assertions.*;

class ShadowAnalysisTest {
    private static final Instant T = Instant.parse("2026-12-22T00:00:00Z");
    private static final String BTC = "BTC-USDT-SWAP";
    private static final Ai SHORT = new Ai("VALID","SHORT","DISSENT","risk",T.plusSeconds(60));

    private static Input input(long id, String stage, Instant at, FlowSnapshot flow) {
        return new Input(id, "d" + id, BTC, stage, "long", "trend", at, 10_000, flow);
    }

    private static FlowSnapshot flow(Instant t, double size, Double rate, Instant next) {
        return flow(t,size,rate,next,true);
    }

    private static FlowSnapshot flow(Instant t, double size, Double rate, Instant next, boolean channelTimes) {
        Instant stamp = t.minusMillis(10);
        var bids = IntStream.range(0, 5).mapToObj(i -> new Level(9999-i, size)).toList();
        var asks = IntStream.range(0, 5).mapToObj(i -> new Level(10001+i, size)).toList();
        Map<String, Instant> times = channelTimes
                ? Map.of("books5",stamp,"trades",stamp,"funding-rate",stamp) : Map.of();
        return new FlowSnapshot(BTC,t,stamp,stamp,"DEMO","OK",
                1d,.7,2d,3d,.4,.5,2d,rate,next,bids,asks,List.of(),
                5*size,5*size,null,null,null,null,
                Map.of("books5","OK","trades","OK","ofi","OK","cvd","OK",
                        "funding-rate",rate == null ? "MISSING" : "OK"),times,times,8,7);
    }

    private static Label label(Instant t, int minutes, double move) {
        return new Label(minutes,"AVAILABLE",t.plusSeconds(60L*minutes),move);
    }

    private static ProbabilityEngine trained() {
        var engine = model();
        for (int i=200; i>30; i--) {
            Instant at = T.minusSeconds(60L * i);
            var event = input(i,"PREPARED",at,flow(at,1,.0005,at.plusSeconds(1800)));
            observe(engine,event,label(at,30,i % 2 == 0 ? 80 : -20));
        }
        return engine;
    }

    @Test void receiptAtSnapshotBoundaryIsUnavailableEvenIfExchangeTimeIsEarlier() {
        var book = flow(T,1,null,null);
        var snapshot = new FlowSnapshot(BTC,T,book.observedAt(),T,"DEMO",book.status(),
                book.ofi(),book.normalizedOfi(),book.multiOfi(),book.cvd(),book.ofiZ(),book.cvdZ(),
                book.spreadBps(),null,null,book.bids(),book.asks(),book.alerts(),
                book.bidDepth(),book.askDepth(),null,null,null,null,book.quality(),
                book.observedTimes(),Map.of("books5",T,"trades",T,"funding-rate",T),8,7);
        var in = input(1,"PREPARED",T,snapshot);
        assertThat(in.flow().status()).isEqualTo("INVALID_SNAPSHOT");
        assertThat(in.flow().bids()).isEmpty();
    }

    @Test void onlyMatureThirtyMinutePricesTrainAndTheirReceiptMustPrecedeTheQuery() {
        var engine = model();
        var event = input(1,"PREPARED",T.minusSeconds(1800),null);
        observe(engine,event,label(event.asOf(),15,51));
        observe(engine,event,label(event.asOf(),60,-25));
        observe(engine,event,new Label(30,"PENDING",T,-50d));
        observe(engine,event,new Label(30,"AVAILABLE",T.minusNanos(1),-50d));
        observe(engine,event,new Label(30,"AVAILABLE",T,Double.NaN));
        observe(engine,event,label(event.asOf(),30,-120));
        observe(engine,event,label(event.asOf(),30,321));
        var cutoff = input(2,"PREPARED",T,null);
        assertThat(predict(engine,cutoff,T.plusSeconds(60)).forecast().samples()).isZero();
        var next = input(3,"PREPARED",T.plusNanos(1),null);
        var f = predict(engine,next,T.plusSeconds(1)).forecast();
        assertThat(f.samples()).isOne();
        assertThat(f.meanDownBps()).isEqualTo(-120);
        assertThat(f.trainedThrough()).isEqualTo(T);
        assertThat(f.available()).isFalse();
    }

    @Test void fundingUsesOnlyTheAnnouncedSettlementInEachWindowAndRowsFreezeTheirPrediction() {
        var engine = trained();
        var input = input(1,"PREPARED",T,flow(T,1,.0005,T.plusSeconds(1800)));
        var p = predict(engine,input,T.plusSeconds(2));
        assertThat(p.forecast().group()).isEqualTo("SYMBOL_REGIME_SIDE_FLOW");
        assertThat(p.edge().direction()).isEqualTo("LONG");
        assertThat(p.edge().buy().requested()).isOne();
        assertThat(p.edge().source()).isEqualTo("BOOK");
        assertThat(p.edge().longSide().totalCostBps()).isEqualTo(17);
        var row = row(input,p,SHORT,List.of(label(T,60,100),label(T,15,100),label(T,30,100)));
        assertThat(row.version()).isEqualTo("shadow-v2");
        assertThat(row.source()).isEqualTo("ONLINE");
        assertThat(row.programSide()).isEqualTo("LONG");
        assertThat(row.regime()).isEqualTo("TREND");
        assertThat(row.ai().stance()).isEqualTo("DISSENT");
        assertThat(row.comparisons()).extracting(Comparison::minutes).containsExactly(15,30,60);
        assertThat(row.comparisons()).extracting(Comparison::longBps).containsExactly(88d,83d,83d);
        assertThat(row.comparisons()).extracting(Comparison::shortBps).containsExactly(-112d,-107d,-107d);
        var middle = row.comparisons().get(1);
        assertThat(middle.programBps()).isEqualTo(83);
        assertThat(middle.mathBps()).isEqualTo(83);
        assertThat(middle.aiBps()).isEqualTo(-107);
        assertThat(middle.flatBps()).isZero();
        assertThat(row.forecast()).isEqualTo(p.forecast());
        assertThat(row.edge()).isEqualTo(p.edge());
        assertThatThrownBy(() -> row.comparisons().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void missingFlowAndFeeAreFlaggedWhileFutureOrStaleMarketEvidenceCannotReplaceTheModel() {
        for (var sample : List.of(FlowSnapshot.unavailable(BTC,T,"DEMO","MISSING"),
                flow(T.plusNanos(1),1,.002,T.plusSeconds(10)),
                flow(T.minusSeconds(5),1,.002,T.plusSeconds(10)))) {
            var in = input(1,"PREPARED",T,sample);
            var p = predict(model(),in,T);
            assertThat(p.edge().source()).isEqualTo("MODELED");
            assertThat(p.edge().buy().averagePrice()).isNull();
            assertThat(p.edge().longSide().totalCostBps()).isEqualTo(12);
            assertThat(p.edge().direction()).isEqualTo("UNAVAILABLE");
            assertThat(p.edge().missing()).contains("NO_OBSERVATIONS");
            var r = row(in,p,null,List.of(label(T,30,40)));
            assertThat(r.flow().fundingRate()).isNull();
            assertThat(r.flow().quality()).containsEntry("fundingAssumption","MODELED_ZERO_FUNDING");
            assertThat(r.comparisons().get(1).programBps()).isEqualTo(28);
            assertThat(r.comparisons().get(1).mathBps()).isNull();
        }
    }

    @Test void aPartialBookNeverTurnsIntoAModeledFullFillOrAFreeTrade() {
        var in = input(1,"PREPARED",T,flow(T,.1,null,null));
        var p = predict(trained(),in,T);
        var r = row(in,p,SHORT,List.of(label(T,30,20)));
        assertThat(r.flow().quality()).containsEntry("funding-rate","MISSING")
                .containsEntry("fundingAssumption","MODELED_ZERO_FUNDING");
        assertThat(p.edge().buy().status()).isEqualTo("PARTIAL");
        assertThat(p.edge().source()).isEqualTo("BOOK");
        var score = r.comparisons().get(1);
        assertThat(score.moveBps()).isEqualTo(20);
        assertThat(score.programBps()).isNull();
        assertThat(score.mathBps()).isNull();
        assertThat(score.aiBps()).isNull();
        assertThat(score.flatBps()).isZero();
    }

    @Test void unverifiedChannelsAndAFutureTrainingCutoffCannotLeakIntoTheDecision() {
        var in = input(1,"PREPARED",T,flow(T,1,.002,T.plusSeconds(10),false));
        var engine = trained();
        assertThat(predict(engine,in,T).edge().source()).isEqualTo("MODELED");
        assertThat(in.flow().quality()).containsEntry("fundingAssumption","MODELED_ZERO_FUNDING");
        var before = input(2,"PREPARED",T.minusSeconds(1800),null);
        observe(engine,before,label(before.asOf(),30,55));
        var next = input(3,"PREPARED",T.plusNanos(1),null);
        var future = predict(engine,next,T.plusSeconds(1));
        assertThat(future.forecast().trainedThrough()).isEqualTo(T);
        var r = row(in,future,SHORT,List.of(label(T,30,40)));
        assertThat(r.source()).isEqualTo("UNAVAILABLE");
        assertThat(r.forecast().raw()).isNull();
        assertThat(r.comparisons().get(1).mathBps()).isNull();
        assertThat(r.comparisons().get(1).aiBps()).isEqualTo(-52);
    }

    @Test void exactZeroAfterRemovingALaterSettlementIsNeitherAMissedGainNorAnAvoidedLoss() {
        var in = input(1,"REJECTED",T,flow(T,1,.000401,T.plusSeconds(1800)));
        var p = predict(trained(),in,T);
        var r = row(in,p,SHORT,List.of(label(T,15,12),label(T,30,16.01)));
        assertThat(r.comparisons().get(0).programBps()).isZero();
        assertThat(r.comparisons().get(1).programBps()).isZero();
        var totals = summary(List.of(r,r));
        assertThat(totals.samples()).isOne();
        assertThat(totals.avoidedLosses()).isZero();
        assertThat(totals.missedGains()).isZero();
    }

    @Test void aShortUsesTheOppositeFundingSignAndAnExplicitFlatScoresZero() {
        var in = new Input(1,"d1",BTC,"PAPER","short","range",T,10000,
                flow(T,1,-.0005,T.plusSeconds(2700)));
        var flat = new Ai("VALID","FLAT","NEUTRAL","flat",T);
        var r = row(in,predict(model(),in,T),flat,List.of(label(T,30,-40),label(T,60,-40)));
        assertThat(r.comparisons().get(1).programBps()).isEqualTo(28d);
        assertThat(r.comparisons().get(2).programBps()).isEqualTo(23d);
        assertThat(r.comparisons().get(1).aiBps()).isZero();
        assertThat(summary(List.of(r)).disagreements()).isZero();
    }

    @Test void missingConflictingAndPrematureLabelsAreNeverConvertedIntoScores() {
        var in = input(1,"PREPARED",T,null);
        var p = predict(trained(),in,T);
        var r = row(in,p,SHORT,List.of(new Label(15,"PENDING",null,991d),
                new Label(30,"AVAILABLE",T.plusSeconds(1799),900d),label(T,60,20),label(T,60,30)));
        assertThat(r.comparisons()).hasSize(3).allSatisfy(c -> {
            assertThat(c.status()).isNotEqualTo("AVAILABLE");
            assertThat(c.moveBps()).isNull();
            assertThat(c.programBps()).isNull();
            assertThat(c.mathBps()).isNull();
            assertThat(c.aiBps()).isNull();
        });
        assertThat(row(in,null,null,List.of()).source()).isEqualTo("UNAVAILABLE");
    }

    @Test void lateOpinionsNeverScoreAndLateMathStaysRetrospective() {
        var in = input(1,"PREPARED",T,null);
        var engine = trained();
        var labels = List.of(label(T,30,100));
        var onTime = predict(engine,in,T.plusSeconds(60));
        var late = predict(engine,in,T.plusSeconds(60).plusNanos(1));
        var lateRow = row(in,late,SHORT,labels);
        assertThat(lateRow.source()).isEqualTo("RETROSPECTIVE");
        assertThat(lateRow.comparisons().get(1).mathBps()).isNull();
        assertThat(lateRow.comparisons().get(1).aiBps()).isEqualTo(-112);
        var lateAi = new Ai("VALID","SHORT","DISSENT","late",T.plusSeconds(60).plusNanos(1));
        assertThat(row(in,onTime,lateAi,labels).ai().status()).isEqualTo("LATE");
        for (var ai : List.of(lateAi, new Ai("VALID","SHORT","DISSENT","early",T.minusNanos(1)),
                new Ai("VALID","NEUTRAL","NONE","unknown",T),
                new Ai("INVALID","LONG","AGREE","bad",T))) {
            var r = row(in,onTime,ai,labels);
            assertThat(r.source()).isEqualTo("ONLINE");
            assertThat(r.comparisons().get(1).mathBps()).isEqualTo(88);
            assertThat(r.comparisons().get(1).aiBps()).isNull();
        }
    }

    @Test void summaryUsesOnlyMatchedThirtyMinuteTriplesAndKeepsRejectedOutcomesSeparate() {
        var engine = trained();
        var a = input(1,"REJECTED",T,null);
        var b = input(2,"REJECTED",T,null);
        var c = input(3,"PAPER",T,null);
        var d = input(4,"HOLD_REVIEW",T,null);
        var first = row(a,predict(engine,a,T),SHORT,List.of(label(T,15,-900),label(T,30,100),label(T,60,900)));
        var noAi = row(b,predict(engine,b,T),null,List.of(label(T,30,-20)));
        var noMath = row(c,predict(engine,c,T.plusSeconds(61)),
                new Ai("VALID","LONG","AGREE","ok",T),List.of(label(T,30,250)));
        var pending = row(d,predict(engine,d,T),null,List.of());
        var s = summary(List.of(first,noAi,noMath,pending));
        assertThat(s.samples()).isEqualTo(4);
        assertThat(s.scored()).isEqualTo(3);
        assertThat(s.aiScored()).isEqualTo(2);
        assertThat(s.mathScored()).isEqualTo(2);
        assertThat(s.disagreements()).isOne();
        assertThat(s.paired()).isOne();
        assertThat(s.programMeanBps()).isEqualTo(88d);
        assertThat(s.mathMeanBps()).isEqualTo(88d);
        assertThat(s.aiMeanBps()).isEqualTo(-112d);
        assertThat(s.rejected()).isEqualTo(2);
        assertThat(s.avoidedLosses()).isOne();
        assertThat(s.missedGains()).isOne();
        assertThat(summary(List.of(noAi,noMath)).programMeanBps()).isNull();
        assertThat(summary(List.of()).paired()).isZero();
    }
}

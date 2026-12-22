package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class FlowWindowTest {
    static final Instant T = Instant.parse("2026-12-22T00:00:00Z");
    static final String BTC = "BTC-USDT-SWAP";
    private final List<FlowSnapshot> events = new ArrayList<>();
    private final FlowWindow flow = new FlowWindow(BTC, "DEMO", T, events::add);

    static List<Level> levels(double best, boolean bid, double first, double second) {
        return List.of(new Level(best, first), new Level(best + (bid ? -1 : 1), second),
                new Level(best + (bid ? -2 : 2), 10), new Level(best + (bid ? -3 : 3), 10),
                new Level(best + (bid ? -4 : 4), 10));
    }

    private void input(int second, double price, double bid, double ask, double signedSize) {
        var observed = T.plusSeconds(second).plusMillis(10);
        var receipt = observed.plusMillis(10);
        flow.book(observed, receipt, second * 11L, levels(price, true, bid, 10), levels(price + 2, false, ask, 10));
        flow.trade(observed, receipt, String.valueOf(100L + second), signedSize);
    }

    private FlowSnapshot at(int s) {
        flow.advance(T.plusSeconds(s));
        return events.get(events.size() - 1);
    }

    @Test void firstLevelChangesDepthAndSignedPrintsUseContractsAndTheSameFiveSecondWindow() {
        for (int s = 0; s <= 5; s++) {
            var observed = T.plusSeconds(s).plusMillis(10);
            var received = observed.plusMillis(15);
            flow.book(observed, received, s * 17L, levels(100, true, s == 0 ? 10 : 12, s == 0 ? 10 : 14),
                    levels(102, false, s == 0 ? 20 : 19, s == 0 ? 10 : 11));
            flow.trade(observed, received, String.valueOf(s), new double[] {200, 2, 2, -3, -4, 8}[s]);
            flow.interest(observed, received, 100 + s);
            flow.funding(observed, received, 0.0001, T.plusSeconds(60));
        }
        var result = at(6);
        assertThat(result.asOf()).isEqualTo(T.plusSeconds(6));
        assertThat(result.ofi()).isEqualTo(3.0);
        assertThat(result.normalizedOfi()).isEqualTo(1.0);
        assertThat(result.multiOfi()).isEqualTo(4.5);
        assertThat(result.cvd()).isEqualTo(5.0);
        assertThat(result.tradeSamples()).isEqualTo(5);
        assertThat(result.bookSamples()).isEqualTo(5);
        assertThat(result.spreadBps()).isCloseTo(198.01980198, within(1e-7));
        assertThat(result.bidDepth()).isEqualTo(56.0);
        assertThat(result.askDepth()).isEqualTo(60.0);
        assertThat(result.depthChangePct()).isCloseTo(5.454545455, within(1e-7));
        assertThat(result.openInterest()).isEqualTo(105.0);
        assertThat(result.openInterestChangePct()).isCloseTo(5.0, within(1e-7));
        assertThat(result.fundingRate()).isEqualTo(0.0001);
        assertThat(result.nextFundingAt()).isEqualTo(T.plusSeconds(60));
        assertThat(result.observedTimes().get("books5")).isEqualTo(T.plusSeconds(5).plusMillis(10));
        assertThat(result.receivedTimes().get("trades")).isEqualTo(T.plusSeconds(5).plusMillis(25));
        assertThat(result.status()).isEqualTo("WARMING_UP");
        assertThat(result.ofiZ()).isNull();
    }

    @Test void repricingAddsNewBestAndRemovesOldOppositeWithoutInventingMissingTicks() {
        input(0, 100, 10, 20, 3);
        for (int s = 1; s <= 5; s++) input(s, 101, 15, 25, -2);
        var rising = at(6);
        assertThat(rising.ofi()).isEqualTo(35.0);
        assertThat(rising.multiOfi()).isCloseTo(60.6666666667, within(1e-7));
        assertThat(rising.cvd()).isEqualTo(-10.0);
        assertThat(rising.priceChangePct()).isCloseTo(0.99009901, within(1e-7));
        assertThat(rising.alerts()).contains("PRICE_CVD_DIVERGENCE");
        for (int s = 6; s <= 10; s++) input(s, 100, 10, 20, 2);
        assertThat(at(11).ofi()).isEqualTo(-35.0);
        assertThat(rising.ofi()).isEqualTo(35.0);
    }

    @Test void zScoresCompareAgainstOnlyCompletedNonOverlappingPastWindows() {
        double bid = 10;
        input(0, 100, bid, 20, 1);
        for (int s = 1; s <= 30; s++) {
            int group = (s - 1) / 5 + 1;
            double step = group == 6 ? 50 : group;
            bid += step;
            input(s, 100, bid, 20, step);
        }
        var current = at(31);
        assertThat(current.status()).isEqualTo("OK");
        assertThat(current.ofi()).isEqualTo(250.0);
        assertThat(current.ofiZ()).isCloseTo(33.2340187158, within(1e-7));
        assertThat(current.cvdZ()).isCloseTo(33.2340187158, within(1e-7));
        assertThat(current.alerts()).contains("OFI_EXTREME", "CVD_EXTREME");
        assertThat(current.quality()).containsEntry("funding-rate", "MISSING").containsEntry("open-interest", "MISSING");
        assertThat(events.stream().filter(s -> s.asOf().equals(T.plusSeconds(26))).findFirst().orElseThrow().ofiZ()).isNull();
    }

    @Test void constantPastWindowsDoNotYieldInfiniteZOrManufacturedZeros() {
        for (int s = 0; s < 40; s++) input(s, 100, 10, 20, 3);
        var steady = at(40);
        assertThat(steady.ofiZ()).isNull();
        assertThat(steady.cvdZ()).isNull();
        assertThat(steady.quality()).containsEntry("ofiZ", "NO_VARIANCE").containsEntry("cvdZ", "NO_VARIANCE");
        assertThat(steady.normalizedOfi()).isNull();
    }

    @Test void pastSpikeLeavingTheSlidingReferenceCannotDistortTheNextZScore() {
        input(0, 100, 10, 20, 1);
        // Extreme first group expires. The next 24 groups contain twelve each of 5 and 15 contracts.
        for (int s = 1; s <= 130; s++) {
            int group = (s - 1) / 5 + 1;
            double quantity = group == 1 ? 1e15 : group == 26 ? 4 : group % 2 == 0 ? 1 : 3;
            input(s, 100, 10, 20, quantity);
        }
        var current = at(131);
        assertThat(current.cvd()).isEqualTo(20.0);
        assertThat(current.cvdZ()).isNotNull().isCloseTo(2.0, within(1e-9));
    }

    @Test void timeReversalCannotBackdateFaultsAcrossAnAlreadyObservedReceipt() {
        input(0, 100, 10, 20, 1);
        var latest = T.plusMillis(1800);
        flow.trade(latest.minusMillis(1), latest, "ok", 5);
        flow.trade(T.plusMillis(1300), T.plusMillis(1301), "late", 7);
        assertThat(events.get(events.size() - 1).status()).isEqualTo("OUT_OF_ORDER");
        assertThat(events.get(events.size() - 1).asOf()).isAfterOrEqualTo(latest);
    }

    @Test void noFutureExchangeTimeOrInvertedReceiptsMayEnterAnExistingSnapshot() {
        input(0, 100, 10, 20, 1);
        flow.trade(T.plusSeconds(3), T.plusSeconds(1), "future", 9);
        assertThat(at(2).status()).isEqualTo("CLOCK_SKEW");
        assertThat(at(2).cvd()).isNull();
        input(3, 100, 15, 22, 2);
        flow.trade(T.plusSeconds(2), T.plusSeconds(4), "late", 8);
        assertThat(at(5).status()).isEqualTo("OUT_OF_ORDER");
        assertThat(at(5).cvd()).isNull();
    }

    @Test void duplicatePrintsNeverCountTwiceAndAReusedIdWithChangedDataInvalidatesTheWindow() {
        for (int s = 0; s <= 5; s++) {
            input(s, 100, 10, 20, 2);
            flow.trade(T.plusSeconds(s).plusMillis(10), T.plusSeconds(s).plusMillis(25), String.valueOf(100 + s), 2);
        }
        assertThat(at(6).cvd()).isEqualTo(10.0);
        flow.trade(T.plusSeconds(5).plusMillis(10), T.plusSeconds(6), "105", 50);
        assertThat(at(7).status()).isEqualTo("CONFLICT");
        assertThat(at(7).cvd()).isNull();
    }

    @Test void staleBooksAndPastSettlementsAreNeverReused() {
        for (int s = 0; s <= 5; s++) input(s, 100, 10, 20, 2);
        flow.funding(T.plusSeconds(5), T.plusSeconds(5).plusMillis(90), 0.0003, T.plusSeconds(7));
        assertThat(at(6).bids()).hasSize(5);
        var stale = at(10);
        assertThat(stale.bids()).isEmpty();
        assertThat(stale.ofi()).isNull();
        assertThat(stale.fundingRate()).isNull();
        assertThat(stale.nextFundingAt()).isNull();
        assertThat(stale.quality()).containsEntry("books5", "STALE").containsEntry("funding-rate", "STALE");
        input(11, 100, 11, 20, 2);
        assertThat(at(12).status()).isEqualTo("GAP");
        assertThat(at(12).ofi()).isNull();
    }

    @Test void missingLevelsSequenceResetAndTradeCapacityInvalidateRatherThanTruncateSilently() {
        var bids = levels(100, true, 10, 10);
        var asks = levels(102, false, 20, 10);
        flow.book(T, T, 1, bids.subList(0, 4), asks);
        assertThat(at(1).status()).isEqualTo("TRUNCATED");
        flow.book(T.plusSeconds(1), T.plusSeconds(1), 300, bids, asks);
        flow.book(T.plusSeconds(2), T.plusSeconds(2), 299, bids, asks);
        assertThat(at(3).status()).isEqualTo("OUT_OF_ORDER");
        for (int i = 0; i < 20000; i++) flow.trade(T.plusSeconds(3), T.plusSeconds(3), Integer.toString(i), 2);
        var crowded = at(4);
        assertThat(crowded.status()).isEqualTo("TRUNCATED");
        assertThat(crowded.cvd()).isNull();
    }
}

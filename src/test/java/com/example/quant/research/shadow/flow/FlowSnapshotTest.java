package com.example.quant.research.shadow.flow;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class FlowSnapshotTest {
    @Test void noCoverageCannotLookLikeZeroFlowOrFreeFunding() {
        var now = Instant.parse("2026-12-22T00:00:00Z");
        var sample = FlowSnapshot.unavailable("ETH-USDT-SWAP", now, "DEMO", "NOT_SUBSCRIBED");
        assertThat(sample.asOf()).isEqualTo(now);
        assertThat(sample.venue()).isEqualTo("DEMO");
        assertThat(sample.observedAt()).isNull();
        assertThat(sample.receivedAt()).isNull();
        assertThat(sample.status()).isEqualTo("NOT_SUBSCRIBED");
        assertThat(sample.quality()).containsEntry("books5", "NOT_SUBSCRIBED").containsEntry("trades", "NOT_SUBSCRIBED")
                .containsEntry("open-interest", "NOT_SUBSCRIBED").containsEntry("funding-rate", "NOT_SUBSCRIBED");
        assertThat(sample.ofi()).isNull();
        assertThat(sample.cvd()).isNull();
        assertThat(sample.fundingRate()).isNull();
        assertThat(sample.openInterest()).isNull();
        assertThat(sample.bids()).isEmpty();
        assertThatThrownBy(() -> sample.bids().add(new Level(1, 1))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> sample.quality().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void publicLevelsAndHistoryAreValidatedAndDeeplyImmutable() {
        assertThatThrownBy(() -> new Level(0, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Level(4, Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        var t = Instant.parse("2026-12-22T00:00:00Z");
        var levels = new java.util.ArrayList<>(List.of(new Level(2.0, 5.5)));
        var sample = new FlowSnapshot("ETH-USDT-SWAP", t, t.minusMillis(15), t.minusMillis(5), "LIVE", "OK",
                2d, 0.1, 5d, 60d, 1d, 2d, 3d, null, null, levels, List.of(new Level(3, 2)), List.of(),
                5.5, 2d, null, null, null, null, Map.of(), Map.of(), Map.of(), 5, 7);
        levels.clear();
        assertThat(sample.bids().get(0).size()).isEqualTo(5.5);
        assertThat(sample.bids().get(0).price()).isEqualTo(2);
    }

    @Test void anAgingFieldExpiresOnEitherClockWhileOtherChannelsRemainIndependent() {
        var t = Instant.parse("2026-12-22T00:00:00Z");
        var times = Map.of("books5", t.minusSeconds(3), "trades", t.minusSeconds(1),
                "open-interest", t.minusSeconds(15), "funding-rate", t.minusSeconds(2));
        var received = Map.of("books5", t.minusMillis(40), "trades", t.minusMillis(40),
                "open-interest", t.minusSeconds(15), "funding-rate", t.minusSeconds(1));
        var sample = new FlowSnapshot("ETH-USDT-SWAP", t, t.minusSeconds(1), t.minusMillis(40), "DEMO", "OK",
                1d, 0.1, 2d, 17d, 3.2d, 5d, 19d, -0.0001, t.plusSeconds(60),
                List.of(new Level(10, 5)), List.of(new Level(11, 7)), List.of("WIDE_SPREAD", "CVD_EXTREME", "OI_JUMP"),
                5d, 7d, 5d, 0.1, 20d, 3d, Map.of("books5", "OK", "trades", "OK", "open-interest", "OK",
                "funding-rate", "OK"), times, received, 5, 7);
        var later = sample.visibleAt(t.plusMillis(1));
        assertThat(later.status()).isEqualTo("STALE");
        assertThat(later.bids()).isEmpty();
        assertThat(later.ofiZ()).isNull();
        assertThat(later.openInterest()).isNull();
        assertThat(later.cvd()).isEqualTo(17d);
        assertThat(later.alerts()).containsExactly("CVD_EXTREME");
        assertThat(later.fundingRate()).isEqualTo(-0.0001);
        assertThat(sample.visibleAt(t)).isSameAs(sample);
    }
}

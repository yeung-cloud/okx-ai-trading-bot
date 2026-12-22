package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.crypto.provider.dto.OIDirection;
import com.example.quant.crypto.provider.okx.OkxFundingHistoryProvider;
import com.example.quant.crypto.provider.okx.OkxOpenInterestHistoryProvider;
import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.example.quant.agent.platform.DirectionalFlowAndAnchorAnalyzer.BTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DirectionalFlowAndAnchorAnalyzerTest {
    private static final Instant NOW = Instant.parse("2026-06-10T12:00:20Z");
    private static final Instant HOUR = Instant.parse("2026-06-10T12:00:00Z");
    private static final String ALT = "ETH-USDT-SWAP";
    private final DirectionCandles candles = mock(DirectionCandles.class);
    private final InMemoryMarketStateStore store = mock(InMemoryMarketStateStore.class);
    private final DirectionalFlowAndAnchorAnalyzer analyzer = new DirectionalFlowAndAnchorAnalyzer(candles, store);

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void volumeBreakVetoIsDirectionalAndRelativeStrengthUsesMatchingClosedFifteens(int sign) {
        String direction = side(sign);
        var btc = btcBreak(sign, 150);
        when(candles.get(BTC, "15m", NOW)).thenReturn(btc);
        var btcHour = bar(HOUR.minusSeconds(3600), 100, 100 + sign, 100);
        when(candles.get(BTC, "1H", NOW)).thenReturn(List.of(btcHour));
        Instant open = HOUR.minusSeconds(900);
        when(candles.get(ALT, "15m", NOW)).thenReturn(List.of(bar(open, 100, 100 + 3 * sign, 100)));

        var result = analyzer.analyze(ALT, direction, null, NOW);
        assertThat(result.btcAligned()).isTrue();
        assertThat(result.relativeAligned()).isTrue();
        assertThat(result.vetoShort()).isEqualTo(sign > 0);
        assertThat(result.vetoLong()).isEqualTo(sign < 0);
        var opposite = analyzer.analyze(ALT, side(-sign), null, NOW);
        assertThat(opposite.btcAligned()).isFalse();
        assertThat(opposite.relativeAligned()).isFalse();

        when(candles.get(ALT, "15m", NOW)).thenReturn(List.of(bar(open.minusSeconds(900), 100, 100 + 3 * sign, 100)));
        assertThat(analyzer.analyze(ALT, direction, null, NOW).relativeAligned()).isFalse();
        when(candles.get(ALT, "15m", NOW)).thenReturn(List.of(bar(open, 100, 100 + sign, 100)));
        assertThat(analyzer.analyze(ALT, direction, null, NOW).relativeAligned()).isFalse();

        when(candles.get(BTC, "15m", NOW)).thenReturn(btcBreak(sign, 149));
        when(candles.get(BTC, "1H", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(3600), 100, 100 - sign, 100)));
        var unconfirmed = analyzer.analyze(ALT, direction, null, NOW);
        assertThat(unconfirmed.btcAligned()).isFalse();
        assertThat(unconfirmed.vetoLong()).isFalse();
        assertThat(unconfirmed.vetoShort()).isFalse();

        var wick = new ArrayList<>(btc);
        wick.set(4, new ContractCandle(open, bd(100), bd(104), bd(96), bd(100), bd(200)));
        when(candles.get(BTC, "15m", NOW)).thenReturn(wick);
        var rejected = analyzer.analyze(ALT, direction, null, NOW);
        assertThat(rejected.vetoLong()).isFalse();
        assertThat(rejected.vetoShort()).isFalse();
    }

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void btcSelfSkipsExternalDirectionalVetoButKeepsItsOwnFlashRange(int sign) {
        when(candles.get(BTC, "15m", NOW)).thenReturn(btcBreak(sign, 250));
        var event = minute(BTC, 0, 100, 101, 99, 100);
        var self = analyzer.analyze(BTC, side(-sign), view(BTC, List.of(event), 0, 0, NOW), NOW);
        assertThat(self.vetoLong()).isFalse();
        assertThat(self.vetoShort()).isFalse();
        assertThat(self.btc1mRange()).isCloseTo(.02, within(1e-10));
        verify(store, never()).snapshot(BTC);
    }

    @Test void earlyDerivativeReadsStayBoundToTheAccountAndOnlyObservedDataCanScore() {
        var latest = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        var asOf = Instant.now().plusSeconds(60);
        var client = mock(OkxRestClient.class);
        attachProviders(client,latest,120,.003);
        var scope = new DirectionCandles.Instrument("DEMO","alpha",true,27L,ALT);
        when(candles.instrument(ALT)).thenReturn(scope);
        var last = List.of(bar(latest.minusSeconds(3600),100,101,100));
        when(candles.get(eq(ALT),eq("1H"),any())).thenReturn(last);
        var before = Instant.now().minusSeconds(1);
        assertThat(analyzer.prepareOi(scope)).isTrue();
        assertThat(analyzer.prepareFunding(scope)).isTrue();
        assertThat(analyzer.prepareOi(scope)).isFalse();
        assertThat(analyzer.prepareFunding(scope)).isFalse();
        assertThat(analyzer.analyze(ALT,"LONG",null,before).oiQuadrant()).isNull();
        assertThat(analyzer.analyze(ALT,"LONG",null,before).fundingHealthy()).isNull();
        assertThat(analyzer.analyze(ALT,"LONG",null,asOf).oiQuadrant()).isEqualTo(OIDirection.LEADING);
        assertThat(analyzer.analyze(ALT,"LONG",null,asOf).fundingHealthy()).isFalse();
        verify(client,times(2)).publicGet(anyString(),any(Duration.class));
        when(client.publicGet(anyString(),any(Duration.class))).thenReturn(null);
        for (var next : List.of(new DirectionCandles.Instrument("DEMO","beta",true,27L,ALT),
                new DirectionCandles.Instrument("LIVE","alpha",true,27L,ALT),
                new DirectionCandles.Instrument("DEMO","alpha",true,28L,ALT))) {
            when(candles.instrument(ALT)).thenReturn(next);
            var missing = analyzer.analyze(ALT,"LONG",null,asOf);
            assertThat(missing.oiQuadrant()).isNull();
            assertThat(missing.fundingHealthy()).isNull();
        }
        analyzer.rebound(new com.example.quant.account.OkxAccountBoundEvent("alpha"));
        when(candles.instrument(ALT)).thenReturn(scope);
        var after = analyzer.analyze(ALT,"LONG",null,asOf);
        assertThat(after.oiQuadrant()).isNull();
        assertThat(after.fundingHealthy()).isNull();
        verify(client,times(10)).publicGet(anyString(),any(Duration.class));
    }

    @Test void btcSelfScoresItsTrendFromOneSnapshotForBothSides() {
        when(candles.get(BTC, "15m", NOW)).thenReturn(btcBreak(-1, 200));
        when(candles.get(BTC, "1H", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(3600), 100, 99, 100)));
        var both = analyzer.analyzeBoth(BTC, null, NOW);
        assertThat(both.longSide().btcAligned()).isFalse();
        assertThat(both.shortSide().btcAligned()).isTrue();
        verify(candles).get(BTC, "15m", NOW);
        verify(candles).get(BTC, "1H", NOW);
    }

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void btcTrendIgnoresAnOpposingLastBarAtTheEmaWarmupBoundary(int sign) {
        for (String frame : List.of("1H", "15m")) {
            int count = frame.equals("1H") ? 50 : 20;
            int seconds = frame.equals("1H") ? 3600 : 900;
            var bars = new ArrayList<ContractCandle>();
            for (int i = 0; i < count; i++) {
                double close = 100 + sign * i;
                bars.add(bar(HOUR.minusSeconds((long) (count - i) * seconds), close + sign, close, 100));
            }
            when(candles.get(BTC, frame, NOW)).thenReturn(bars);
        }
        // On the same 15m bar, the alt's relative return points against the BTC EMA trend.
        when(candles.get(ALT, "15m", NOW)).thenReturn(List.of(
                bar(HOUR.minusSeconds(900), 100, 100 - 3 * sign, 100)));
        var aligned = analyzer.analyze(ALT, side(sign), null, NOW);
        var opposite = analyzer.analyze(ALT, side(-sign), null, NOW);
        assertThat(aligned.btcAligned()).isTrue();
        assertThat(opposite.btcAligned()).isFalse();
        assertThat(aligned.relativeAligned()).isTrue();
        assertThat(opposite.relativeAligned()).isFalse();
        var self = analyzer.analyzeBoth(BTC, null, NOW);
        assertThat(self.longSide().relativeAligned()).isTrue();
        assertThat(self.shortSide().relativeAligned()).isTrue();
    }

    @Test void oneAndFiveMinuteFlashRangesIncludeCurrentBtcCandleAndExcludeOldOutlier() {
        var live = List.of(minute(BTC, 5, 100, 160, 40, 100),
                minute(BTC, 4, 100, 101, 97, 100), minute(BTC, 0, 100, 103, 99, 101));
        when(store.intrabarMinutesAt(BTC, NOW)).thenReturn(live);
        when(candles.get(BTC, "1m", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(60), 100, 100, 1)));
        var flash = analyzer.analyze(ALT, "LONG", null, NOW);
        assertThat(flash.btc1mRange()).isCloseTo(.04, within(1e-10));
        assertThat(flash.btc5mRange()).isCloseTo(.06, within(1e-10));
    }

    @Test void lateBtcShockCannotTripTheEarlierBrake() {
        var minute = minute(BTC, 0, 100, 150, 50, 104);
        var late = new CandleEvent(BTC, "1m", minute.openTime(), minute.open(), minute.high(), minute.low(),
                minute.close(), minute.volume(), false, HOUR, NOW.plusSeconds(1));
        when(store.intrabarMinutesAt(BTC, NOW)).thenReturn(List.of(late));
        var assessment = analyzer.analyzeBoth(ALT, null, NOW);
        assertThat(assessment.longSide().btc1mRange()).isZero();
        assertThat(assessment.shortSide().btc5mRange()).isZero();
    }

    @Test void oldLiveShockStillCountsInFiveMinuteWindowButCannotTriggerOneMinuteBrake() {
        var earlierShock = minute(BTC, 3, 100, 104, 98, 101);
        when(store.intrabarMinutesAt(BTC, NOW)).thenReturn(List.of(earlierShock));
        when(candles.get(BTC, "1m", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(60), 100, 100, 1)));
        var result = analyzer.analyze(ALT, "SHORT", null, NOW);
        assertThat(result.btc5mRange()).isCloseTo(.06, within(1e-10));
        assertThat(result.btc1mRange()).isCloseTo(.002, within(1e-10));
    }

    @ParameterizedTest @ValueSource(ints = {-1, 1})
    void signedFlowUsesDirectionalCandlesAndDetectsOpposingFreshAggressorTape(int sign) {
        String direction = side(sign);
        var minute = minute(ALT, 0, 100, 102, 98, 100 + sign);
        var aligned = analyzer.analyze(ALT, direction,
                view(ALT, List.of(minute), sign > 0 ? 95 : 5, sign > 0 ? 5 : 95, NOW), NOW);
        assertThat(aligned.cvdAligned()).isTrue();
        assertThat(aligned.divergence()).isFalse();
        var oppositeTape = view(ALT, List.of(minute), sign > 0 ? 0 : 100, sign > 0 ? 100 : 0, NOW);
        var divergent = analyzer.analyze(ALT, direction, oppositeTape, NOW);
        assertThat(divergent.cvdAligned()).isFalse();
        assertThat(divergent.divergence()).isTrue();
        var stale = view(ALT, List.of(minute), sign > 0 ? 0 : 100, sign > 0 ? 100 : 0, NOW.minusSeconds(90));
        assertThat(analyzer.analyze(ALT, direction, stale, NOW).cvdAligned()).isTrue();
        var missing = analyzer.analyze(ALT, direction, null, NOW);
        assertThat(missing.cvdAligned()).isFalse();
        assertThat(missing.divergence()).isFalse();
    }

    @Test void missingProvidersLeaveOiAndFundingUnknown() {
        when(candles.get(ALT, "1H", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(3600), 100, 101, 100)));
        var missing = analyzer.analyze(ALT, "LONG", null, NOW);
        assertThat(missing.oiQuadrant()).isNull();
        assertThat(missing.fundingHealthy()).isNull();
    }

    @ParameterizedTest @CsvSource({"1,120,LEADING", "1,80,FOLLOWING_WEAK", "-1,120,CAPITULATION", "-1,80,WEAK_DOWN"})
    void providerSamplesUseMatchingPriceHourAndSideSpecificFundingBoundary(int sign, int latestOi, OIDirection expected) {
        var latest = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        var asOf = Instant.now().plusSeconds(60);
        var client = mock(OkxRestClient.class);
        attachProviders(client, latest, latestOi, sign * .003);
        when(candles.get(ALT, "1H", asOf)).thenReturn(List.of(
                bar(latest.minusSeconds(7200), 100, 100 - sign, 100),
                bar(latest.minusSeconds(3600), 100, 100 + sign, 100)));
        var measured = analyzer.analyze(ALT, side(sign), null, asOf);
        assertThat(measured.oiQuadrant()).isEqualTo(expected);
        assertThat(measured.fundingHealthy()).isFalse();
        assertThat(analyzer.analyze(ALT, side(-sign), null, asOf).fundingHealthy()).isTrue();
        when(candles.get(ALT, "1H", asOf)).thenReturn(List.of(bar(latest.minusSeconds(7200), 100, 100 + sign, 100)));
        assertThat(analyzer.analyze(ALT, side(sign), null, asOf).oiQuadrant()).isNull();
    }

    @Test void oldProviderMeasurementsRemainUnknownEvenWhenTheFetchSucceeds() {
        var latest = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        var asOf = Instant.now().plusSeconds(60);
        attachProviders(mock(OkxRestClient.class), latest.minusSeconds(36000), 150, .0001);
        when(candles.get(ALT, "1H", asOf)).thenReturn(List.of(bar(latest.minusSeconds(39600), 100, 101, 100)));
        var stale = analyzer.analyze(ALT, "LONG", null, asOf);
        assertThat(stale.oiQuadrant()).isNull();
        assertThat(stale.fundingHealthy()).isNull();
    }

    private void attachProviders(OkxRestClient client, Instant latest, int latestOi, double rate) {
        var mapper = new ObjectMapper();
        var oi = mapper.createObjectNode().put("code", "0");
        var points = oi.putArray("data");
        points.addObject().put("ts", latest.minusSeconds(3600).toEpochMilli()).put("oiCcy", "100");
        points.addObject().put("ts", latest.toEpochMilli()).put("oiCcy", latestOi);
        var funding = mapper.createObjectNode().put("code", "0");
        var fundingPoints = funding.putArray("data");
        for (int i = 2; i >= 0; i--) {
            fundingPoints.addObject().put("fundingTime", latest.minusSeconds(i * 28800L).toEpochMilli())
                    .put("fundingRate", rate);
        }
        when(client.publicGet(contains("open-interest-history"), any(Duration.class))).thenReturn(oi);
        when(client.publicGet(contains("funding-rate-history"), any(Duration.class))).thenReturn(funding);
        ReflectionTestUtils.setField(analyzer, "oi", new OkxOpenInterestHistoryProvider("okx", client));
        ReflectionTestUtils.setField(analyzer, "funding", new OkxFundingHistoryProvider("okx", client));
    }

    private static List<ContractCandle> btcBreak(int sign, double volume) {
        var bars = new ArrayList<ContractCandle>();
        for (int i = 5; i >= 2; i--) bars.add(bar(HOUR.minusSeconds(i * 900L), 100, 100, 100));
        bars.add(bar(HOUR.minusSeconds(900), 100, 100 + 2 * sign, volume));
        return bars;
    }

    private static ContractCandle bar(Instant t, double open, double close, double volume) {
        return new ContractCandle(t, bd(open), bd(Math.max(open, close) + .1),
                bd(Math.min(open, close) - .1), bd(close), bd(volume));
    }

    private static CandleEvent minute(String symbol, int minutesAgo, double open, double high, double low, double close) {
        var t = HOUR.minusSeconds(minutesAgo * 60L);
        return new CandleEvent(symbol, "1m", t, bd(open), bd(high), bd(low), bd(close), bd(100), minutesAgo > 0, t, t);
    }

    private static SymbolMarketView view(String symbol, List<CandleEvent> minutes, int buys, int sells, Instant last) {
        return new SymbolMarketView(symbol, minutes, null, null, null, null, null, null,
                bd(buys), bd(sells), last);
    }

    private static BigDecimal bd(double value) { return BigDecimal.valueOf(value); }
    private static String side(int sign) { return sign > 0 ? "LONG" : "SHORT"; }


    @Test void selfBtcBrakeReadsTheCurrentObservedRangeWithoutLeakingItIntoClosedFeatures() {
        var feed = new InMemoryMarketStateStore();
        var current = minute(BTC, 0, 100, 105, 98, 104);
        feed.accept(current);
        feed.accept(new CandleEvent(BTC, "1m", HOUR, bd(100), bd(180), bd(10), bd(110), bd(100),
                false, HOUR, NOW.plusSeconds(1)));
        var closed = feed.decisionSnapshot(BTC, NOW);
        assertThat(closed.candles1m()).isEmpty();
        var result = new DirectionalFlowAndAnchorAnalyzer(candles, feed).analyzeBoth(BTC, closed, NOW);
        assertThat(result.longSide().btc1mRange()).isCloseTo(.07, within(1e-10));
        assertThat(result.shortSide().btc5mRange()).isCloseTo(.07, within(1e-10));
        assertThat(result.longSide().cvdAligned()).isFalse();
        assertThat(result.shortSide().cvdAligned()).isFalse();
    }

    @Test void aSuccessfulColdFetchAfterTheDecisionTimeDoesNotRewriteThatDecision() {
        attachProviders(mock(OkxRestClient.class), HOUR, 150, .0001);
        when(candles.get(ALT, "1H", NOW)).thenReturn(List.of(bar(HOUR.minusSeconds(3600), 100, 101, 100)));
        var result = analyzer.analyzeBoth(ALT, null, NOW);
        assertThat(result.longSide().oiQuadrant()).isNull();
        assertThat(result.longSide().fundingHealthy()).isNull();
        assertThat(result.shortSide().fundingHealthy()).isNull();
    }
}

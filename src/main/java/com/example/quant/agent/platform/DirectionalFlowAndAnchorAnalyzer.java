package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.OpenInterestSnapshotRepository;
import com.example.quant.crypto.ShortTermOpenInterest;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.crypto.provider.ProviderCache;
import com.example.quant.crypto.provider.dto.FundingHistorySnapshot;
import com.example.quant.crypto.provider.dto.OIDirection;
import com.example.quant.crypto.provider.dto.OpenInterestHistorySnapshot;
import com.example.quant.crypto.provider.okx.OkxFundingHistoryProvider;
import com.example.quant.crypto.provider.okx.OkxOpenInterestHistoryProvider;
import com.example.quant.pit.Visibility;
import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DirectionalFlowAndAnchorAnalyzer {
    static final String BTC = "BTC-USDT-SWAP";
    private static final Duration REQUEST_LIMIT = Duration.ofSeconds(3);
    private final DirectionCandles candles;
    private final InMemoryMarketStateStore store;
    private static final class Sources {
        final ShortTermOpenInterest localOi = new ShortTermOpenInterest();
        final ProviderCache<String, OpenInterestHistorySnapshot> oi =
                new ProviderCache<>("direction-oi", Duration.ofMinutes(5), Duration.ofMinutes(5));
        final ProviderCache<String, FundingHistorySnapshot> funding =
                new ProviderCache<>("direction-funding", Duration.ofMinutes(15), Duration.ofMinutes(15));
    }
    private final java.util.Map<DirectionCandles.Instrument,Sources> windows =
            new java.util.LinkedHashMap<>(32,0.75f,true);

    private synchronized Sources sources(DirectionCandles.Instrument key) {
        var sources = windows.computeIfAbsent(key, ignored -> new Sources());
        if (windows.size() > DirectionCandles.LIMIT) windows.remove(windows.keySet().iterator().next());
        return sources;
    }

    @org.springframework.context.event.EventListener
    synchronized void rebound(com.example.quant.account.OkxAccountBoundEvent event) {
        windows.keySet().removeIf(k -> k != null && event.username().equals(k.owner()));
    }

    boolean prepareOi(DirectionCandles.Instrument key) {
        return oi != null && sources(key).oi.prepare(key.symbol(), symbol -> oi.fetch(symbol,REQUEST_LIMIT));
    }

    boolean prepareFunding(DirectionCandles.Instrument key) {
        return funding != null && sources(key).funding.prepare(key.symbol(), symbol -> funding.fetch(symbol,REQUEST_LIMIT));
    }

    @Autowired(required = false) private OpenInterestSnapshotRepository snapshots;
    @Autowired(required = false) private OkxOpenInterestHistoryProvider oi;
    @Autowired(required = false) private OkxFundingHistoryProvider funding;

    public DirectionalFlowAndAnchorAnalyzer(DirectionCandles candles, InMemoryMarketStateStore store) {
        this.candles = candles;
        this.store = store;
    }

    // The scanner constructs its providers locally. Supply the same adapters in installations
    // that do not register provider beans.
    @Autowired(required = false)
    void configureProviders(OkxRestClient client) {
        if (oi == null) oi = new OkxOpenInterestHistoryProvider("okx", client);
        if (funding == null) funding = new OkxFundingHistoryProvider("okx", client);
    }

    public record Result(boolean cvdAligned, boolean divergence, OIDirection oiQuadrant,
                         Boolean fundingHealthy, boolean btcAligned, boolean relativeAligned,
                         boolean vetoLong, boolean vetoShort, double btc5mRange, double btc1mRange,
                         boolean oppositeCvdAligned) {
        public Result(boolean cvdAligned, boolean divergence, OIDirection oiQuadrant, Boolean fundingHealthy,
                      boolean btcAligned, boolean relativeAligned, boolean vetoLong, boolean vetoShort,
                      double btc5mRange, double btc1mRange) {
            this(cvdAligned, divergence, oiQuadrant, fundingHealthy, btcAligned, relativeAligned,
                    vetoLong, vetoShort, btc5mRange, btc1mRange, divergence);
        }

        private Result withOppositeCvd(boolean opposite) {
            if (opposite == oppositeCvdAligned) return this;
            return new Result(cvdAligned, divergence, oiQuadrant, fundingHealthy, btcAligned, relativeAligned,
                    vetoLong, vetoShort, btc5mRange, btc1mRange, opposite);
        }
    }

    public record Both(Result longSide, Result shortSide) {
        public Both {
            // Keep observed opposite pulses available even to single-side analyze/score callers.
            longSide = longSide.withOppositeCvd(shortSide.cvdAligned());
            shortSide = shortSide.withOppositeCvd(longSide.cvdAligned());
        }
    }

    public Both analyzeBoth(String symbol, SymbolMarketView view, Instant now) {
        var recent = recentMinutes(view, now);
        double delta = signedFlow(recent, view, now);
        double priceMove = recent.isEmpty() ? 0 : change(recent.get(0).open(), recent.get(recent.size() - 1).close());
        boolean self = BTC.equalsIgnoreCase(symbol);
        var btc15 = candles.get(BTC, "15m", now);
        var btcHour = candles.get(BTC, "1H", now);
        var target15 = self ? btc15 : candles.get(symbol, "15m", now);
        var targetHour = self ? btcHour : candles.get(symbol, "1H", now);
        double btcReturn = lastReturn(btc15);
        double targetReturn = lastReturn(target15);
        boolean btcBull;
        boolean btcBear;
        int n = btcHour.size();
        if (n >= 50) {
            double close = btcHour.get(n - 1).close().doubleValue();
            double fast = DirectionalStructureAnalyzer.ema(btcHour, n, 20);
            double slow = DirectionalStructureAnalyzer.ema(btcHour, n, 50);
            btcBull = close > fast && fast > slow;
            btcBear = close < fast && fast < slow;
        } else {
            double btcHourReturn = lastReturn(btcHour);
            btcBull = btcReturn > 0 && btcHourReturn > 0;
            btcBear = btcReturn < 0 && btcHourReturn < 0;
        }
        boolean sameBar = !target15.isEmpty() && !btc15.isEmpty()
                && target15.get(target15.size() - 1).timestamp().equals(btc15.get(btc15.size() - 1).timestamp());
        double relativeReturn = sameBar ? targetReturn - btcReturn : 0;
        boolean relativeBull;
        boolean relativeBear;
        if (self) {
            relativeBull = true;
            relativeBear = true;
        } else if (btc15.size() >= 20) {
            double close = btc15.get(btc15.size() - 1).close().doubleValue();
            double ema20 = DirectionalStructureAnalyzer.ema(btc15, btc15.size(), 20);
            relativeBull = close > ema20;
            relativeBear = close < ema20;
        } else {
            relativeBull = relativeReturn > 0;
            relativeBear = relativeReturn < 0;
        }
        int breakout = self ? 0 : volumeBreak(btc15);
        // 仅急涨急跌保护允许使用已到达的盘中振幅，不能混入晚到数据或丢掉已知的收盘冲击。
        List<CandleEvent> closedBtc = self ? recent : recentMinutes(store == null ? null : store.decisionSnapshot(BTC, now), now);
        List<CandleEvent> liveBtc = store == null ? List.of() : recentMinutes(store.intrabarMinutesAt(BTC, now), now);
        if (liveBtc.isEmpty() && self) liveBtc = recent;
        var currentMinute = now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        var forming = liveBtc.stream().filter(c -> c.openTime().equals(currentMinute)).toList();
        double oneMinuteRange = Math.max(range(candles.get(BTC, "1m", now)), liveRange(forming, 1));
        double fiveMinuteRange = Math.max(range(candles.get(BTC, "5m", now)),
                Math.max(liveRange(liveBtc, 5), liveRange(closedBtc, 5)));
        var context = sources(candles.instrument(symbol));
        OIDirection quadrant = oiQuadrant(context, symbol, targetHour, recent, now);
        BigDecimal rate = fundingRate(context, symbol, now);
        Result longSide = new Result(delta > 0.10, priceMove > 0 && delta < -0.10, quadrant,
                rate == null ? null : rate.doubleValue() < 0.003,
                btcBull, relativeBull,
                breakout < 0, breakout > 0, fiveMinuteRange, oneMinuteRange);
        Result shortSide = new Result(delta < -0.10, priceMove < 0 && delta > 0.10, quadrant,
                rate == null ? null : rate.doubleValue() > -0.003,
                btcBear, relativeBear,
                breakout < 0, breakout > 0, fiveMinuteRange, oneMinuteRange);
        return new Both(longSide, shortSide);
    }

    public Result analyze(String symbol, String direction, SymbolMarketView view, Instant now) {
        Both both = analyzeBoth(symbol, view, now);
        return "LONG".equals(direction) ? both.longSide() : both.shortSide();
    }

    private static List<CandleEvent> recentMinutes(SymbolMarketView view, Instant now) {
        return view == null ? List.of() : recentMinutes(view.candles1m(), now);
    }

    private static List<CandleEvent> recentMinutes(List<CandleEvent> bars, Instant now) {
        if (bars == null) return List.of();
        return bars.stream().filter(c -> c != null && c.eventTime() != null
                && !Visibility.availableAt(c).isAfter(now) && c.openTime() != null && !c.openTime().isAfter(now)
                && c.openTime().isAfter(now.minusSeconds(300)) && c.open() != null && c.open().signum() > 0
                && c.high() != null && c.low() != null && c.close() != null && c.volume() != null).toList();
    }

    // The tape is a 60-second observation. The volume-weighted candle-body estimate
    // supplies context for the other minutes without treating OHLC as signed executions.
    private static double signedFlow(List<CandleEvent> recent, SymbolMarketView view, Instant now) {
        double signed = 0, volume = 0;
        for (var c : recent) {
            double span = c.high().subtract(c.low()).doubleValue();
            if (span <= 0) continue;
            double size = c.volume().doubleValue();
            signed += size * c.close().subtract(c.open()).doubleValue() / span;
            volume += size;
        }
        double estimate = volume > 0 ? signed / volume : 0;
        if (view == null || view.lastUpdateAt() == null || view.lastUpdateAt().isAfter(now)
                || view.lastUpdateAt().isBefore(now.minusSeconds(60))
                || view.buyTradeVolume60s() == null || view.sellTradeVolume60s() == null
                || view.buyTradeVolume60s().add(view.sellTradeVolume60s()).signum() <= 0) return estimate;
        double tape = 2 * view.tradeBuyImbalance().doubleValue() - 1;
        return volume > 0 ? 0.6 * tape + 0.4 * estimate : tape;
    }

    private OIDirection oiQuadrant(Sources context, String symbol, List<ContractCandle> hours, List<CandleEvent> minutes, Instant now) {
        if (oi != null && !hours.isEmpty()) {
            var response = context.oi.get(symbol, key -> oi.fetch(key, REQUEST_LIMIT));
            var point = response.data();
            if (response.isUsable() && point != null && point.oiChange1h() != null
                    && visible(response.fetchedAt(), now) && visible(point.fetchedAt(), now)
                    && fresh(point.snapshotAt(), now, Duration.ofMinutes(75))) {
                var matched = hours.stream().filter(c -> Math.abs(Duration.between(
                        c.timestamp().plusSeconds(3600), point.snapshotAt()).toMinutes()) <= 5).reduce((a, b) -> b);
                if (matched.isPresent()) {
                    var bar = matched.get();
                    return OIDirection.classify(bar.close().subtract(bar.open()), point.oiChange1h());
                }
            }
        }
        if (snapshots == null || minutes.size() < 4) return null;
        try {
            var sample = snapshots.findById(symbol).orElse(null);
            if (sample == null || !visible(sample.getObservedAt(), now) || sample.getOpenInterest() == null) return null;
            var previous = context.localOi.previous(symbol, sample.getObservedAt().toEpochMilli(),
                    sample.getOpenInterest(), now.toEpochMilli());
            return previous == null ? null : OIDirection.classify(
                    minutes.get(minutes.size() - 1).close().subtract(minutes.get(0).open()),
                    sample.getOpenInterest().subtract(previous));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private BigDecimal fundingRate(Sources context, String symbol, Instant now) {
        if (funding == null) return null;
        var response = context.funding.get(symbol, key -> funding.fetch(key, REQUEST_LIMIT));
        var point = response.data();
        if (!response.isUsable() || point == null || point.currentRate() == null
                || !visible(response.fetchedAt(), now) || !visible(point.fetchedAt(), now)
                || !fresh(point.snapshotAt(), now, Duration.ofHours(9))) return null;
        return point.currentRate();
    }

    private static boolean visible(Instant fetchedAt, Instant now) {
        return fetchedAt != null && !fetchedAt.isAfter(now);
    }

    private static boolean fresh(Instant at, Instant now, Duration maxAge) {
        return at != null && !at.isAfter(now) && !at.isBefore(now.minus(maxAge));
    }

    static int volumeBreak(List<ContractCandle> bars) {
        if (bars.size() < 5) return 0;
        int last = bars.size() - 1;
        var keyLevels = bars.subList(last - 4, last);
        double mean = keyLevels.stream().mapToDouble(c -> c.volume().doubleValue()).average().orElse(0);
        var bar = bars.get(last);
        if (mean <= 0 || bar.volume().doubleValue() < 1.5 * mean) return 0;
        if (keyLevels.stream().allMatch(c -> bar.close().compareTo(c.low()) < 0)) return -1;
        if (keyLevels.stream().allMatch(c -> bar.close().compareTo(c.high()) > 0)) return 1;
        return 0;
    }

    private static double liveRange(List<CandleEvent> recent, int length) {
        if (recent.isEmpty()) return 0;
        var window = recent.subList(Math.max(0, recent.size() - length), recent.size());
        var high = window.stream().map(CandleEvent::high).max(BigDecimal::compareTo).orElseThrow();
        var low = window.stream().map(CandleEvent::low).min(BigDecimal::compareTo).orElseThrow();
        return high.subtract(low).doubleValue() / window.get(0).open().doubleValue();
    }

    private static double range(List<ContractCandle> bars) {
        if (bars.isEmpty()) return 0;
        var c = bars.get(bars.size() - 1);
        return c.high().subtract(c.low()).doubleValue() / c.open().doubleValue();
    }

    private static double lastReturn(List<ContractCandle> bars) {
        if (bars.isEmpty()) return 0;
        var last = bars.get(bars.size() - 1);
        return change(last.open(), last.close());
    }

    private static double change(BigDecimal start, BigDecimal end) {
        return start.signum() > 0 ? end.subtract(start).doubleValue() / start.doubleValue() : 0;
    }
}

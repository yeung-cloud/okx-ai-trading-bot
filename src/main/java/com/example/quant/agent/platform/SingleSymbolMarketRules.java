package com.example.quant.agent.platform;

import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

/** 不依赖模型、配置或远程调用的 K 线计算。 */
final class SingleSymbolMarketRules {
    private SingleSymbolMarketRules() {}

    /** 断流前的分钟不能用来补足预热、ATR、方向或杠杆判断的窗口。 */
    static SymbolMarketView entryView(SymbolMarketView view, BigDecimal price) {
        if (view == null) return null;
        var bars = view.candles1m();
        int start = bars == null || bars.isEmpty() ? 0 : bars.size() - 1;
        while (start > 0 && bars.get(start - 1).openTime().plusSeconds(60).equals(bars.get(start).openTime())) start--;
        if (start == 0 && price.equals(view.lastPrice())) return view;
        // 同一有效报价供所有方向分支使用，REST 不会为旧成交带、盘口或 K 线刷新时间。
        return new SymbolMarketView(view.symbol(), start == 0 ? bars : List.copyOf(bars.subList(start, bars.size())),
                view.latestTick(), view.latestBook(), price, view.spreadBps(), view.top5BidDepthUsdt(),
                view.top5AskDepthUsdt(), view.buyTradeVolume60s(), view.sellTradeVolume60s(),
                view.lastUpdateAt(), view.decisionSequence());
    }

    /** 只接纳已收盘的整 5 分钟。端点固定在决策时刻前最近的整桶，任何缺口都截断序列。 */
    static List<double[]> closed5mBars(List<ContractCandle> rest5m, List<MarketEvent.CandleEvent> minutes, Instant now) {
        long last = Math.floorDiv(now.getEpochSecond(), 300L) * 300L - 300L;
        Map<Long, double[]> complete = new HashMap<>();
        if (rest5m != null) {
            for (var bar : rest5m) {
                if (bar == null || bar.timestamp() == null || bar.timestamp().getNano() != 0
                        || !DirectionCandles.valid(bar)) continue;
                long start = bar.timestamp().getEpochSecond();
                if (start > last || start % 300L != 0) continue;
                complete.put(start, new double[]{bar.open().doubleValue(), bar.high().doubleValue(),
                        bar.low().doubleValue(), bar.close().doubleValue(), bar.volume().doubleValue()});
            }
        }
        Map<Long, MarketEvent.CandleEvent> byMinute = new HashMap<>();
        for (var bar : com.example.quant.pit.PitCandleView.closedMinutes(minutes, now)) {
            if (bar.openTime().getNano() == 0 && bar.openTime().getEpochSecond() % 60 == 0)
                byMinute.put(bar.openTime().getEpochSecond(), bar);
        }
        var series = new ArrayDeque<double[]>();
        for (long start = last; series.size() < 60; start -= 300L) {
            var bar = complete.get(start);
            if (bar == null) bar = aggregate(byMinute, start);
            if (bar == null) break;
            series.addFirst(bar);
        }
        return List.copyOf(series);
    }

    private static double[] aggregate(Map<Long, MarketEvent.CandleEvent> minutes, long start) {
        var first = minutes.get(start);
        if (first == null) return null;
        double high = first.high().doubleValue(), low = first.low().doubleValue(), volume = 0;
        double close = 0;
        for (int i = 0; i < 5; i++) {
            var bar = minutes.get(start + i * 60L);
            if (bar == null || !first.symbol().equals(bar.symbol())) return null;
            high = Math.max(high, bar.high().doubleValue());
            low = Math.min(low, bar.low().doubleValue());
            close = bar.close().doubleValue();
            volume += bar.volume().doubleValue();
        }
        if (!Double.isFinite(high) || !Double.isFinite(volume) || low <= 0) return null;
        return new double[]{first.open().doubleValue(), high, low, close, volume};
    }

    static double computeEma(List<double[]> bars, int period) {
        if (bars.isEmpty() || period <= 0) return -1;
        double k = 2.0 / (period + 1.0);
        double ema = bars.get(0)[3];
        for (int i = 1; i < bars.size(); i++) {
            ema = bars.get(i)[3] * k + ema * (1.0 - k);
        }
        return ema;
    }

    static double computeEfficiencyRatio(List<double[]> bars, int window) {
        if (bars == null || bars.size() < 4 || window < 4) return 0.0;
        int w = Math.min(window, bars.size());
        int start = bars.size() - w;
        double net = Math.abs(bars.get(bars.size() - 1)[3] - bars.get(start)[0]);
        double path = Math.abs(bars.get(start)[3] - bars.get(start)[0]);
        for (int i = start + 1; i < bars.size(); i++) {
            path += Math.abs(bars.get(i)[3] - bars.get(i - 1)[3]);
        }
        if (path <= 1e-18) return 0.0;
        return Math.min(1.0, net / path);
    }

    static double computeAdx(List<double[]> bars, int period) {
        if (bars == null || bars.size() < 8) return -1.0;
        int n = bars.size();
        int p = Math.min(period, Math.max(5, (n - 2) / 2));
        if (n < p + 2) return -1.0;
        double smoothTr = 0.0, smoothPlusDm = 0.0, smoothMinusDm = 0.0;
        for (int i = 1; i <= p; i++) {
            double h = bars.get(i)[1], l = bars.get(i)[2];
            double prevH = bars.get(i - 1)[1], prevL = bars.get(i - 1)[2], prevC = bars.get(i - 1)[3];
            double upMove = h - prevH;
            double downMove = prevL - l;
            smoothPlusDm += (upMove > downMove && upMove > 0) ? upMove : 0.0;
            smoothMinusDm += (downMove > upMove && downMove > 0) ? downMove : 0.0;
            smoothTr += Math.max(h - l, Math.max(Math.abs(h - prevC), Math.abs(l - prevC)));
        }
        List<Double> dxValues = new ArrayList<>();
        double dx0 = calcDx(smoothTr, smoothPlusDm, smoothMinusDm);
        if (dx0 >= 0) dxValues.add(dx0);
        for (int i = p + 1; i < n; i++) {
            double h = bars.get(i)[1], l = bars.get(i)[2];
            double prevH = bars.get(i - 1)[1], prevL = bars.get(i - 1)[2], prevC = bars.get(i - 1)[3];
            double upMove = h - prevH;
            double downMove = prevL - l;
            double plusDm = (upMove > downMove && upMove > 0) ? upMove : 0.0;
            double minusDm = (downMove > upMove && downMove > 0) ? downMove : 0.0;
            double tr = Math.max(h - l, Math.max(Math.abs(h - prevC), Math.abs(l - prevC)));
            smoothTr = smoothTr - (smoothTr / p) + tr;
            smoothPlusDm = smoothPlusDm - (smoothPlusDm / p) + plusDm;
            smoothMinusDm = smoothMinusDm - (smoothMinusDm / p) + minusDm;
            double dx = calcDx(smoothTr, smoothPlusDm, smoothMinusDm);
            if (dx >= 0) dxValues.add(dx);
        }
        if (dxValues.isEmpty()) return -1.0;
        int initCount = Math.min(p, dxValues.size());
        double adx = 0.0;
        for (int i = 0; i < initCount; i++) adx += dxValues.get(i);
        adx /= initCount;
        for (int i = initCount; i < dxValues.size(); i++) {
            adx = ((adx * (p - 1)) + dxValues.get(i)) / p;
        }
        return adx;
    }

    private static double calcDx(double tr, double plusDm, double minusDm) {
        if (tr <= 1e-18) return -1.0;
        double plusDi = 100.0 * plusDm / tr;
        double minusDi = 100.0 * minusDm / tr;
        double sum = plusDi + minusDi;
        return sum <= 1e-18 ? 0.0 : 100.0 * Math.abs(plusDi - minusDi) / sum;
    }

    static int countEmaCrosses(List<double[]> bars, int period, int lookback) {
        if (bars == null || bars.size() < 4 || period <= 0) return 0;
        double k = 2.0 / (period + 1.0);
        double ema = bars.get(0)[3];
        int start = Math.max(1, bars.size() - lookback);
        int crosses = 0;
        int prevSign = 0;
        for (int i = 1; i < bars.size(); i++) {
            ema = bars.get(i)[3] * k + ema * (1.0 - k);
            if (i >= start) {
                double diff = bars.get(i)[3] - ema;
                int sign = diff > 0 ? 1 : (diff < 0 ? -1 : 0);
                if (sign != 0) {
                    if (prevSign != 0 && sign != prevSign) {
                        crosses++;
                    }
                    prevSign = sign;
                }
            }
        }
        return crosses;
    }

    enum ShortTermRegime {
        RANGING, TRENDING, BREAKOUT, TRANSITION
    }

    static ShortTermRegime detectShortTermRegime(List<double[]> bars5m) {
        return detectShortTermRegime(null, bars5m);
    }

    static ShortTermRegime detectShortTermRegime(BigDecimal livePrice, List<double[]> bars5m) {
        if (bars5m == null || bars5m.size() < 6) {
            return ShortTermRegime.TRANSITION;
        }
        if (livePrice != null && detectBreakoutDirection(livePrice, bars5m) != null) {
            return ShortTermRegime.BREAKOUT;
        }
        int emaPeriod = Math.min(20, bars5m.size());
        double er = computeEfficiencyRatio(bars5m, Math.min(12, bars5m.size()));
        double adx = computeAdx(bars5m, 14);
        int crosses = countEmaCrosses(bars5m, emaPeriod, Math.min(12, bars5m.size()));
        if (er >= 0.50 || (adx >= 28.0 && crosses <= 1)) {
            return ShortTermRegime.TRENDING;
        }
        if (er < 0.30 && ((adx >= 0 && adx < 22.0) || crosses >= 3)) {
            return ShortTermRegime.RANGING;
        }
        return ShortTermRegime.TRANSITION;
    }

    /**
     * 突破启动态识别：近 15m 放量（量比 >= 1.5x）且涨跌幅 >= 0.45% 并逼近/突破 60m 区间极值（>=92% 或 <=8%）。
     * 优先抢占滞后的 ER/ADX 震荡标签，防止暴涨/暴跌启动初期逆势摸顶抄底。
     */
    static String detectBreakoutDirection(BigDecimal livePrice, List<double[]> bars5m) {
        if (livePrice == null || livePrice.signum() <= 0 || bars5m == null || bars5m.size() < 6) {
            return null;
        }
        int n = bars5m.size();
        double ref15 = bars5m.get(n - 3)[0];
        if (ref15 <= 0) return null;
        double live = livePrice.doubleValue();
        double chg15Pct = (live - ref15) / ref15 * 100.0;
        if (Math.abs(chg15Pct) < 0.45) return null;

        int w = Math.min(12, n);
        int start = n - w;
        double hi = bars5m.get(start)[1], lo = bars5m.get(start)[2];
        double volSum = 0.0;
        int baseVolCount = Math.max(1, w - 2);
        for (int i = start; i < n; i++) {
            hi = Math.max(hi, bars5m.get(i)[1]);
            lo = Math.min(lo, bars5m.get(i)[2]);
            if (i < n - 2) volSum += bars5m.get(i)[4];
        }
        if (hi <= lo) return null;
        double posPct = (live - lo) / (hi - lo) * 100.0;
        double avgPrevVol = volSum / baseVolCount;
        double recentMaxVol = Math.max(bars5m.get(n - 1)[4], bars5m.get(n - 2)[4]);
        double volRatio = avgPrevVol > 1e-12 ? recentMaxVol / avgPrevVol : 1.0;
        if (volRatio < 1.5) return null;

        if (chg15Pct >= 0.45 && posPct >= 92.0) return "向上突破";
        if (chg15Pct <= -0.45 && posPct <= 8.0) return "向下破位";
        return null;
    }

    static boolean hasConfirmedReversal(String side, BigDecimal livePrice, List<ContractCandle> rest5m,
                                        List<MarketEvent.CandleEvent> minutes, Instant now) {
        if (livePrice == null || livePrice.signum() <= 0 || now == null) return false;
        var bars = closed5mBars(rest5m, minutes, now);
        if (bars.size() < 20) return false;
        double ema20 = computeEma(bars, 20);
        // 最近三个完整连续的 5m 桶与 EMA20 共用同一收盘边界。
        double reference15m = bars.get(bars.size() - 3)[0];
        double live = livePrice.doubleValue();
        if (!Double.isFinite(live) || !Double.isFinite(ema20) || ema20 <= 0 || reference15m <= 0) return false;
        if ("long".equalsIgnoreCase(side)) return live < ema20 && live < reference15m;
        return "short".equalsIgnoreCase(side) && live > ema20 && live > reference15m;
    }

}

package com.example.quant.fund;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read-only observation. Never issues signals to the original trading agents. */
@RestController
public class FundMarketController {
    private final OkxMarketService market;

    public FundMarketController(OkxMarketService market) {
        this.market = market;
    }

    record Reading(String symbol, String confirmed, String candidate, int streak,
                   double return6h, double amplitudeRatio, double efficiency12h, boolean blockedByRegime) {}
    record Snapshot(Instant cutoff, Instant expiresAt, List<Reading> markets) {}

    @GetMapping("/api/quant/fund/markets")
    public Snapshot markets() {
        AuthUserContext.currentUsername().orElseThrow(() -> new SecurityException("请先登录"));
        Instant cutoff = Instant.now().truncatedTo(ChronoUnit.HOURS);
        var readings = List.of("BTC-USDT-SWAP", "ETH-USDT-SWAP").stream()
                .map(symbol -> classify(symbol, market.candles(symbol, "1H", 300, Duration.ofSeconds(4)), cutoff))
                .toList();
        if (!Instant.now().truncatedTo(ChronoUnit.HOURS).equals(cutoff))
            throw new IllegalStateException("跨小时，请刷新行情");
        return new Snapshot(cutoff, cutoff.plusSeconds(3600), readings);
    }

    static Reading classify(String symbol, List<ContractCandle> bars, Instant cutoff) {
        int n = bars.size();
        if (n < 88 || n > 300 || !cutoff.equals(cutoff.truncatedTo(ChronoUnit.HOURS)))
            throw new IllegalArgumentException("收盘数据不足");
        double[] amplitude = new double[n], close = new double[n];
        String active = "", previous = "";
        int streak = 0, safe = 0;
        double change = 0, ratio = 0, efficiency = 0;
        for (int i = 0; i < n; i++) {
            ContractCandle b = bars.get(i);
            double lo = b.low().doubleValue(), hi = b.high().doubleValue(), open = b.open().doubleValue();
            close[i] = b.close().doubleValue();
            if (!cutoff.minusSeconds(3600L * (n - i)).equals(b.timestamp())
                    || !(lo > 0 && Double.isFinite(hi) && lo <= Math.min(open, close[i])
                    && hi >= Math.max(open, close[i])) || b.volume().signum() < 0)
                throw new IllegalArgumentException("小时线缺失或异常");
            amplitude[i] = (hi - lo) / close[i];
            if (i < 85) continue;
            double recent = 0, baseline = 0, distance = 0;
            for (int j = i - 85; j <= i - 14; j++) baseline += amplitude[j];
            for (int j = i - 13; j <= i; j++) recent += amplitude[j];
            for (int j = i - 11; j <= i; j++) distance += Math.abs(close[j] - close[j - 1]);
            if (!(baseline > 0)) throw new IllegalArgumentException("振幅基准不可用");
            change = close[i] / close[i - 6] - 1;
            ratio = (recent / 14) / (baseline / 72);
            efficiency = distance == 0 ? 0 : Math.abs(close[i] - close[i - 12]) / distance;
            String candidate = change <= -0.04 ? "free_fall" : ratio >= 1.5 ? "nervous"
                    : efficiency < 0.35 ? "ranging" : "calm";
            streak = candidate.equals(previous) ? streak + 1 : 1;
            previous = candidate;
            safe = candidate.equals("free_fall") ? 0 : safe + 1;
            if (streak >= 3) active = candidate;
        }
        if (active.isEmpty()) throw new IllegalStateException("当前行情尚未连续确认");
        return new Reading(symbol, active, previous, streak, change, ratio, efficiency,
                safe < 3 || active.equals("free_fall"));
    }
}

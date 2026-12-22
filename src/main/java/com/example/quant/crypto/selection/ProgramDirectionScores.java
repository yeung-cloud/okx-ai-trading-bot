package com.example.quant.crypto.selection;

import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.crypto.dto.ContractKlineAnalysis;
import com.example.quant.crypto.provider.DataQuality;
import com.example.quant.crypto.provider.dto.FundingHistorySnapshot;
import com.example.quant.market.DirectionBias;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 仅供历史对照。programSide 是正式信号，preferredSide 及其分项不反馈给交易。
 * 双侧使用相同的可用维度和 V2 权重，缺失值不参与分母。单边才有的 ATH 突破分不参与对照。
 */
public record ProgramDirectionScores(BigDecimal longScore, BigDecimal shortScore, String regime,
                                     String programSide, String preferredSide, Map<String, BigDecimal> factors) {
    public ProgramDirectionScores {
        factors = Collections.unmodifiableMap(new LinkedHashMap<>(factors));
    }

    public static ProgramDirectionScores evaluate(ContractCandidate candidate) {
        return evaluate(candidate, candidate == null ? null : candidate.createdAt());
    }

    public static ProgramDirectionScores evaluate(ContractCandidate candidate, Instant decisionTime) {
        if (candidate == null) return new ProgramDirectionScores(null, null, "UNKNOWN", "NONE", "NONE", Map.of());
        String original = candidate.trendDirection() == DirectionBias.BULLISH ? "LONG"
                : candidate.trendDirection() == DirectionBias.BEARISH ? "SHORT" : "NONE";
        if (decisionTime == null || !known(candidate.createdAt(), decisionTime)) {
            return new ProgramDirectionScores(null, null, "UNKNOWN", original, original, Map.of());
        }
        var k = candidate.klineAnalysis();
        boolean closed = k != null && known(k.decisionCandleTimestamp(), decisionTime.minusSeconds(300));
        String regime = !closed ? "UNKNOWN" : "RANGE".equals(k.structure()) ? "RANGE"
                : directional(k.trend20m()) || directional(k.trend1h()) || directional(k.trend4h()) ? "TREND" : "UNKNOWN";
        Map<String, BigDecimal> factors = new LinkedHashMap<>();
        BigDecimal longScore = sideScore(candidate, decisionTime, regime, DirectionBias.BULLISH, factors);
        BigDecimal shortScore = sideScore(candidate, decisionTime, regime, DirectionBias.BEARISH, factors);
        int comparison = longScore == null || shortScore == null ? 0 : longScore.compareTo(shortScore);
        String preferred = comparison > 0 ? "LONG" : comparison < 0 ? "SHORT" : original;
        return new ProgramDirectionScores(longScore, shortScore, regime, original, preferred, factors);
    }

    private static BigDecimal sideScore(ContractCandidate c, Instant at, String regime, DirectionBias side,
                                        Map<String, BigDecimal> factors) {
        var values = new EnumMap<V2ScoreDimension, BigDecimal>(V2ScoreDimension.class);
        var oi = c.openInterestHistory();
        var funding = c.fundingHistory();
        if (oi != null && funding != null && c.changePercent24h() != null
                && Objects.equals(c.instId(), oi.instId()) && Objects.equals(c.instId(), funding.instId())
                && funding.dataQuality() == FundingHistorySnapshot.DataQuality.FRESH
                && known(oi.snapshotAt(), at) && known(oi.fetchedAt(), at)
                && known(funding.snapshotAt(), at) && known(funding.fetchedAt(), at)) {
            V2SelectionScoreCalculator.derivatives(c, side).ifPresent(value ->
                    values.put(V2ScoreDimension.DERIVATIVES, value.min(BigDecimal.valueOf(100)).max(BigDecimal.ZERO)));
        }
        var rs = c.relativeStrength();
        if (rs != null && Objects.equals(c.instId(), rs.instId()) && known(rs.windowEnd(), at)
                && (rs.dataQuality() == DataQuality.AVAILABLE || rs.dataQuality() == DataQuality.FRESH)) {
            V2SelectionScoreCalculator.relativeStrength(c, side)
                    .ifPresent(value -> values.put(V2ScoreDimension.RELATIVE_STRENGTH, value));
        }
        boolean bullish = side == DirectionBias.BULLISH;
        BigDecimal structure = switch (regime) {
            case "TREND" -> trend(c.klineAnalysis(), bullish);
            case "RANGE" -> range(c.klineAnalysis(), bullish);
            default -> null;
        };
        if (structure != null) values.put(V2ScoreDimension.MARKET_STRUCTURE, structure);
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        for (var entry : values.entrySet()) {
            var dimension = entry.getKey();
            factors.put((bullish ? "LONG_" : "SHORT_") + dimension.name(), entry.getValue());
            sum = sum.add(dimension.weight().multiply(entry.getValue()));
            weight = weight.add(dimension.weight());
        }
        return weight.signum() == 0 ? null : sum.divide(weight, 6, RoundingMode.HALF_UP);
    }

    private static BigDecimal trend(ContractKlineAnalysis k, boolean bullish) {
        int available = 0, aligned = 0;
        for (String trend : new String[]{k.trend20m(), k.trend1h(), k.trend4h()}) {
            if (!directional(trend)) continue;
            available++;
            if ((bullish ? "UP" : "DOWN").equals(trend)) aligned++;
        }
        return percentage(aligned, available);
    }

    private static BigDecimal range(ContractKlineAnalysis k, boolean bullish) {
        int available = 0, aligned = 0;
        if (k.rsi20m() != null && k.rsi20m().signum() >= 0 && k.rsi20m().compareTo(BigDecimal.valueOf(100)) <= 0) {
            available++;
            if (bullish ? k.rsi20m().compareTo(BigDecimal.valueOf(38)) <= 0
                    : k.rsi20m().compareTo(BigDecimal.valueOf(62)) >= 0) aligned++;
        }
        var bars = k.recentClosed5mCandles();
        if (bars.size() >= 2) {
            ContractCandle previous = bars.get(bars.size() - 2);
            ContractCandle latest = bars.get(bars.size() - 1);
            if (valid(previous) && valid(latest) && latest.timestamp().equals(k.decisionCandleTimestamp())
                    && previous.timestamp().plusSeconds(300).equals(latest.timestamp())) {
                available++;
                boolean reclaim = bullish ? latest.low().compareTo(previous.low()) < 0 && latest.close().compareTo(previous.low()) > 0
                        : latest.high().compareTo(previous.high()) > 0 && latest.close().compareTo(previous.high()) < 0;
                if (reclaim && (bullish ? latest.close().compareTo(latest.open()) > 0
                        : latest.close().compareTo(latest.open()) < 0)) aligned++;
            }
        }
        return percentage(aligned, available);
    }

    private static boolean known(Instant value, Instant at) { return value != null && !value.isAfter(at); }
    private static boolean directional(String trend) { return "UP".equals(trend) || "DOWN".equals(trend); }
    private static BigDecimal percentage(int aligned, int available) {
        return available == 0 ? null : BigDecimal.valueOf(100L * aligned)
                .divide(BigDecimal.valueOf(available), 6, RoundingMode.HALF_UP);
    }

    private static boolean valid(ContractCandle candle) {
        return candle != null && candle.timestamp() != null && candle.low() != null && candle.low().signum() > 0
                && candle.open() != null && candle.close() != null && candle.high() != null
                && candle.low().compareTo(candle.open().min(candle.close())) <= 0
                && candle.high().compareTo(candle.open().max(candle.close())) >= 0;
    }
}

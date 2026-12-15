package com.example.quant.fund;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;

/** Per-fund research parameters. Percentages use percentage points (0.5 = 0.5%). */
public record FundConfig(@JsonProperty(required = true) long version, BigDecimal capital,
                         int minLeverage, int maxLeverage, Limit trade, Limit daily, Limit drawdown) {
    private static final BigDecimal PERSONAL_CEILING = new BigDecimal("200");

    public FundConfig {
        if (version < 0) throw new IllegalArgumentException("基金版本无效");
        positive(capital, "初始本金");
        if (minLeverage < 1 || maxLeverage < minLeverage || maxLeverage > 100)
            throw new IllegalArgumentException("杠杆范围必须为 1 至 100 的整数，最低值不能高于最高值");
        if (trade == null || daily == null || drawdown == null)
            throw new IllegalArgumentException("请分别填写单笔、单日和最大回撤限制");
    }

    public static FundConfig defaults() {
        return new FundConfig(0, new BigDecimal("1000"), 1, 20,
                new Limit(null, new BigDecimal("0.5")), new Limit(null, new BigDecimal("3")),
                new Limit(null, new BigDecimal("15")));
    }

    FundConfig nextVersion() {
        return new FundConfig(Math.incrementExact(version), capital, minLeverage, maxLeverage, trade, daily, drawdown);
    }

    public record Limit(BigDecimal amount, BigDecimal percent) {
        public Limit {
            if (amount == null && percent == null) throw new IllegalArgumentException("金额和百分比须至少填写一项");
            if (amount != null) positive(amount, "亏损金额");
            if (percent != null) {
                positive(percent, "亏损百分比");
                if (percent.compareTo(BigDecimal.valueOf(100)) > 0)
                    throw new IllegalArgumentException("亏损百分比不能超过 100%");
            }
        }

        private BigDecimal capped(BigDecimal basis, int hardPercent) {
            BigDecimal value = basis.multiply(BigDecimal.valueOf(hardPercent, 2));
            if (amount != null) value = value.min(amount);
            if (percent != null) value = value.min(basis.multiply(percent.movePointLeft(2)));
            return value;
        }
    }

    BigDecimal tradeBudget(BigDecimal equity, boolean nervous) {
        BigDecimal cap = trade.capped(equity, 1).min(PERSONAL_CEILING);
        return nervous ? cap.multiply(new BigDecimal("0.5")) : cap;
    }

    BigDecimal dailyBudget(BigDecimal start) {
        return daily.capped(start, 3);
    }

    BigDecimal drawdownBudget(BigDecimal peak) {
        return drawdown.capped(peak, 15);
    }

    private static void positive(BigDecimal n, String field) {
        if (n == null || n.signum() <= 0 || n.scale() > 8 || (long) n.precision() - n.scale() > 12)
            throw new IllegalArgumentException(field + "必须为正数，最多 12 位整数和 8 位小数");
    }
}

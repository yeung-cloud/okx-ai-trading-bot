package com.example.quant.agent.platform;

import com.example.quant.config.TradingMode;

/** Scope the lifecycle of every versioned position to the exchange environment which accepted it. */
public final class FixedSymbolExchangeScope {
    private FixedSymbolExchangeScope() {}

    static String capture(TradingMode mode) {
        if (mode == null || !mode.writesEnabled())
            throw new IllegalStateException("ENTRY_EXCHANGE_MODE_UNKNOWN: 新仓需要确定的 DEMO 或 LIVE 交易环境");
        return mode.name();
    }

    public static void requireMatch(String policyJson, String exchangeMode, TradingMode current) {
        if (policyJson == null && !"DEMO".equals(exchangeMode) && !"LIVE".equals(exchangeMode)) return;
        requireMode(exchangeMode, current);
    }

    public static void requireMode(String exchangeMode, TradingMode current) {
        if (current == null || !current.writesEnabled() || !current.name().equals(exchangeMode)) {
            throw new IllegalStateException("EXCHANGE_MODE_MISMATCH: 原仓环境 " + exchangeMode + " 与当前环境 " + current + " 不一致");
        }
    }
}

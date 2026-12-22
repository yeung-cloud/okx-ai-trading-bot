package com.example.quant.agent.platform;

import com.example.quant.config.TradingMode;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.okxtrade.TradingOperationContext;
import com.example.quant.okxtrade.TradingOperationType;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** System exits share the existing protection ledger. A transport failure leaves an outstanding
 * market leg for reconcile()/retire() to query by its original client ID, even after restart. */
final class SingleSymbolSystemExit {
    private final SingleSymbolProtectionLegRepository legs;
    private final OkxOrderGateway gateway;
    private final TradingMode mode;

    SingleSymbolSystemExit(SingleSymbolProtectionLegRepository legs, OkxOrderGateway gateway, TradingMode mode) {
        this.legs = legs;
        this.gateway = gateway;
        this.mode = mode;
    }

    boolean submit(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, OkxPositionMode accountMode,
                   BigDecimal reference, String cause) {
        return submit(agent, trade, accountMode, reference, cause, () -> true);
    }

    boolean submit(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, OkxPositionMode accountMode,
                   BigDecimal reference, String cause, java.util.function.BooleanSupplier priceCurrent) {
        if (mode == null || !mode.writesEnabled() || accountMode == null || agent.getRunMode() == TradingAgentRunMode.PAPER
                || !agent.getId().equals(trade.getAgentId()) || !agent.getUserName().equals(trade.getUserName())
                || !agent.getActiveSymbol().equalsIgnoreCase(trade.getSymbol()) || !"OPEN".equals(trade.getStatus())
                || !agent.getActivePositionSide().equalsIgnoreCase(trade.getDirection())) {
            throw new IllegalStateException("SYSTEM_EXIT_IDENTITY_MISMATCH");
        }
        if (trade.getExitPolicyJson() != null || trade.getExchangeMode() != null && !"UNKNOWN".equals(trade.getExchangeMode()))
            FixedSymbolExchangeScope.requireMode(trade.getExchangeMode(), mode);
        if ("EXIT_EXECUTION_PENDING".equals(trade.getProtectionStatus())
                || "AWAITING_POSITION_UPDATE".equals(trade.getProtectionStatus())) return false;
        var existing = legs.findByTradeIdOrderByGenerationAsc(trade.getId());
        if (existing.stream().anyMatch(SingleSymbolSystemExit::pendingExit)) return false;
        int generation = existing.stream().filter(l -> "E".equals(l.role)).mapToInt(l -> l.generation).max().orElse(0) + 1;
        var leg = new SingleSymbolProtectionLeg(trade.getId(), "E", generation);
        leg.clientId = "CLOSE" + Long.toHexString(trade.getId()) + "E" + Integer.toHexString(generation);
        leg.market = true;
        leg.orderType = "market";
        leg.referencePrice = reference;
        leg.requestedSize = trade.getContractSize();
        leg.targetPrice = reference;
        leg.fallbackReason = cause;
        leg.exchangeState = "submitting";
        String side = agent.getActivePositionSide();
        Map<String, String> payload = new LinkedHashMap<>(Map.of("instId", trade.getSymbol(), "mgnMode",
                "isolated", "autoCxl", "true", "clOrdId", leg.clientId));
        if (accountMode == OkxPositionMode.LONG_SHORT) payload.put("posSide", side);
        var context = TradingOperationContext.of(TradingOperationType.CLOSE_POSITION, trade.getUserName(),
                leg.clientId, "SYSTEM_CLOSE_" + trade.getId()).withDirection(side).withSubmissionCheck(() -> {
                    if (!priceCurrent.getAsBoolean()) throw new IllegalStateException("SYSTEM_EXIT_PRICE_STALE");
                });
        // client_id is a primary key. Another runner racing the same generation cannot also send.
        if (!priceCurrent.getAsBoolean()) return false;
        legs.saveAndFlush(leg);
        if (!priceCurrent.getAsBoolean()) {
            // 请求尚未发出，关闭本次本地占位。已发送但结果未知的请求始终交给原对账流程。
            leg.exchangeState = "rejected";
            leg.terminal = true;
            legs.saveAndFlush(leg);
            return false;
        }
        try {
            var response = gateway.closePosition(payload, context);
            com.example.quant.okxtrade.OkxCloseReceipt.require(response, payload);
            return true;
        } catch (OrderNotSubmittedException | OkxApiRejectedException definite) {
            leg.exchangeState = "rejected";
            leg.terminal = true;
            legs.saveAndFlush(leg);
            throw definite;
        }
    }

    private static boolean discretionaryClose(SingleSymbolProtectionLeg leg) {
        return "E".equals(leg.role) && leg.clientId != null && leg.clientId.startsWith("CLOSE");
    }

    /** 主动平仓明确未发、被拒或零成交撤销时，恢复保护并按新行情重评。硬退出与部分成交继续对账。 */
    static boolean unexecutedClaim(SingleSymbolProtectionLeg leg) {
        return discretionaryClose(leg) && leg.terminal && leg.confirmedFill != null && leg.confirmedFill.signum() == 0
                && ("rejected".equals(leg.exchangeState) || "canceled".equals(leg.exchangeState)
                        || "mmp_canceled".equals(leg.exchangeState));
    }

    /** Older open trades could persist a terminal zero fill with the original "submitting" state. */
    static boolean unresolvedLegacyClose(SingleSymbolProtectionLeg leg) {
        return discretionaryClose(leg) && leg.terminal && leg.confirmedFill.signum() == 0 && !unexecutedClaim(leg);
    }

    boolean latestCloseUnexecuted(Long tradeId) {
        return legs.findByTradeIdOrderByGenerationAsc(tradeId).stream()
                .filter(SingleSymbolSystemExit::discretionaryClose)
                .max(java.util.Comparator.comparingInt(leg -> leg.generation))
                .filter(SingleSymbolSystemExit::unexecutedClaim).isPresent();
    }

    private static boolean pendingExit(SingleSymbolProtectionLeg leg) {
        if (discretionaryClose(leg)) return !unexecutedClaim(leg);
        if ("E".equals(leg.role)) return !leg.terminal || leg.confirmedFill.signum() > 0;
        if (leg.terminal) return false;
        if (leg.market) return true;
        return List.of("S", "A", "T").contains(leg.role) && (leg.childOrderIds != null
                || leg.confirmedFill.signum() > 0 || "effective".equals(leg.exchangeState));
    }
}

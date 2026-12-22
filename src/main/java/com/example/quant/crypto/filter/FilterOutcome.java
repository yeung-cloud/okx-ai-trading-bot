package com.example.quant.crypto.filter;

import java.util.List;
import java.util.Map;
import com.example.quant.agent.market.OrderBookLiquiditySnapshot;

/**
 * UniverseHardFilter 批量执行结果。
 *
 * @param passed   通过所有 Filter 的输入
 * @param rejected 被某 Filter 拒绝的输入及拒绝原因
 * @param funnel   漏斗统计
 */
public record FilterOutcome(
        List<FilterContext> passed,
        List<RejectedCandidate> rejected,
        FilterFunnel funnel,
        Map<String, OrderBookLiquiditySnapshot> books
) {
    public FilterOutcome(List<FilterContext> passed, List<RejectedCandidate> rejected, FilterFunnel funnel) {
        this(passed, rejected, funnel, Map.of());
    }
    public record RejectedCandidate(FilterContext context, FilterResult rejection) {
    }
}

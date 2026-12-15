package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxPositionMode;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static com.example.quant.agent.platform.SingleSymbolLiveEntry.EntryRiskException;

/** Pre-trade facts for a new USDT-linear isolated position. All risk fractions use entry notional. */
final class SingleSymbolEntryRisk {
    private static final BigDecimal ONE = BigDecimal.ONE;

    private static final BigDecimal MARGIN_BUFFER_FACTOR = new BigDecimal("0.90");

    record Plan(BigDecimal entry, BigDecimal stop, BigDecimal firstTarget, BigDecimal maxContracts,
                boolean longSide, ExitPolicy policy, BigDecimal suggestedPct) {}

    // LiveEntry requotes and replans synchronously on each retry. Bind only this agent's
    // new order, without resizing a pending intent.
    private static final ThreadLocal<EntrySizing> ACTIVE_ENTRY = new ThreadLocal<>();

    static final class EntrySizing implements AutoCloseable {
        private final TradingAgentEntity agent;
        private final double multiplier;
        private final BigDecimal equity;
        private final EntrySizing previous;

        private EntrySizing(TradingAgentEntity agent, double multiplier, BigDecimal equity) {
            this.equity = equity;
            this.agent = agent;
            this.multiplier = multiplier;
            this.previous = ACTIVE_ENTRY.get();
        }

        @Override public void close() {
            if (previous == null) ACTIVE_ENTRY.remove();
            else ACTIVE_ENTRY.set(previous);
        }
    }

    static EntrySizing forEntry(TradingAgentEntity agent, double multiplier, BigDecimal equity) {
        var sizing = new EntrySizing(agent, multiplier, equity);
        ACTIVE_ENTRY.set(sizing);
        return sizing;
    }

    static BigDecimal exchangeEquity(TradingAgentEntity agent, SingleSymbolTradeRecordRepository trades,
                                     com.example.quant.config.TradingMode mode) {
        BigDecimal base = agent.getAllocatedBudgetUsdt();
        if (base == null) return BigDecimal.ZERO;
        var pnl = trades.settledAgentNet(agent.getUserName(), agent.getId(), FixedSymbolExchangeScope.capture(mode));
        return base.add(pnl == null ? BigDecimal.ZERO : pnl);
    }

    private static BigDecimal sizingEquity(TradingAgentEntity agent) {
        var sizing = ACTIVE_ENTRY.get();
        return sizing != null && sizing.agent == agent ? sizing.equity : agent.currentEquityUsdt();
    }

    static BigDecimal lossRate(com.example.quant.config.ContractProperties contracts,
                               com.example.quant.config.AgentProperties agents) {
        BigDecimal percent = agents.risk().singleTradeRiskPercent();
        BigDecimal rate = contracts.maxSingleLossRate();
        return rate == null || percent == null ? BigDecimal.ZERO : rate.min(percent.movePointLeft(2));
    }

    static BigDecimal lossLimitedSize(TradingAgentEntity agent, BigDecimal equity, BigDecimal rate,
                                      Plan plan, OkxInstrumentRules rules) {
        var sizing = ACTIVE_ENTRY.get();
        double multiplier = sizing != null && sizing.agent == agent ? sizing.multiplier : 1.0;
        if (equity == null || equity.signum() <= 0 || rate == null || rate.signum() <= 0
                || rate.compareTo(ONE) > 0 || !Double.isFinite(multiplier) || multiplier <= 0) {
            throw new EntryRiskException("ENTRY_LOSS_BUDGET_UNKNOWN: 单笔风险预算不可用");
        }
        BigDecimal budget = equity.min(sizingEquity(agent)).multiply(rate)
                .multiply(BigDecimal.valueOf(Math.min(1.0, multiplier)));
        BigDecimal perContract = lossPerContract(plan.entry(), plan.stop(), plan.policy(), rules);
        BigDecimal cap = rules.floorToLot(budget.divide(perContract, 24, RoundingMode.DOWN));
        if (cap.compareTo(rules.minSize()) < 0)
            throw new EntryRiskException("ENTRY_LOSS_MIN_SIZE: 最小下单量的预计止损和往返成本超过单笔风险预算");
        return cap;
    }

    static BigDecimal lossPerContract(BigDecimal entry, BigDecimal stop, ExitPolicy policy, OkxInstrumentRules rules) {
        return entry.subtract(stop).abs().add(entry.multiply(policy.costFraction())).multiply(rules.contractValue());
    }

    static Plan plan(TradingAgentEntity agent, String symbol, String side, BigDecimal entry,
                     OkxInstrumentRules rules, ExitPolicy policy, BigDecimal reference, BigDecimal suggestedStop, int leverage) {
        var sizing = ACTIVE_ENTRY.get();
        double multiplier = sizing != null && sizing.agent == agent ? sizing.multiplier : 1.0;
        return plan(agent, symbol, side, entry, rules, policy, reference, suggestedStop, leverage, multiplier);
    }

    static Plan plan(TradingAgentEntity agent, String symbol, String side, BigDecimal entry,
                     OkxInstrumentRules rules, ExitPolicy policy, BigDecimal reference, BigDecimal suggestedStop,
                     int leverage, double riskMultiplier) {
        if (entry == null || entry.signum() <= 0 || rules.tickSize().signum() <= 0
                || !symbol.equals(rules.instId()) || !symbol.equals(rules.contractValueCurrency() + "-USDT-SWAP")
                || !("long".equals(side) || "short".equals(side))) {
            throw new EntryRiskException("ENTRY_INSTRUMENT_UNKNOWN: 无法确认线性 USDT 合约、方向或报价精度");
        }
        boolean longSide = "long".equals(side);
        BigDecimal costMove = entry.multiply(policy.costFraction());
        // Carry the suggested percentage from the analysis quote onto the fresh executable quote.
        // Compute tick counts against the original denominator to avoid an extra tick at an exact boundary.
        BigDecimal suggestedPct = policy.rPct();
        BigDecimal quote = BigDecimal.valueOf(100);
        BigDecimal proposedStop = longSide ? quote.subtract(suggestedPct) : quote.add(suggestedPct);
        if (suggestedStop != null) {
            if (reference == null || reference.signum() <= 0 || suggestedStop.signum() <= 0
                    || (longSide ? suggestedStop.compareTo(reference) >= 0 : suggestedStop.compareTo(reference) <= 0)) {
                throw new EntryRiskException("ENTRY_STOP_DIRECTION: 建议止损不在入场价的亏损方向");
            }
            quote = reference;
            proposedStop = suggestedStop;
            suggestedPct = reference.subtract(suggestedStop).abs().movePointRight(2)
                    .divide(reference, java.math.MathContext.DECIMAL128);
        }
        BigDecimal tickSize = rules.tickSize();
        BigDecimal proposedTicks = entry.multiply(proposedStop).divide(quote.multiply(tickSize), 0,
                longSide ? RoundingMode.FLOOR : RoundingMode.CEILING);
        BigDecimal floorDistance = entry.multiply(policy.minimumRiskFraction());
        BigDecimal boundary = longSide ? entry.subtract(floorDistance) : entry.add(floorDistance);
        BigDecimal floorStop = tick(boundary, tickSize, !longSide);
        BigDecimal candidate = proposedTicks.multiply(tickSize);
        BigDecimal stop = longSide ? candidate.min(floorStop) : candidate.max(floorStop);
        BigDecimal distance = entry.subtract(stop).abs();
        if (stop.signum() <= 0 || distance.signum() <= 0 || distance.compareTo(entry) >= 0) {
            throw new EntryRiskException("ENTRY_STOP_GRID: 成本和价格步长下没有有效的初始止损");
        }
        BigDecimal effectivePct = distance.movePointRight(2).divide(entry, java.math.MathContext.DECIMAL128);
        policy = ExitPolicyResolver.calibrate(agent, policy.withRiskPct(effectivePct), leverage);
        BigDecimal targetMove = distance.multiply(policy.tp1R());
        BigDecimal tp;
        try {
            tp = ExitLadder.targets(entry, distance, longSide, policy, rules).tp1();
        } catch (IllegalArgumentException invalidTargets) {
            throw new EntryRiskException("ENTRY_TARGET_GRID: " + invalidTargets.getMessage());
        }
        if (targetMove.compareTo(costMove) <= 0 || tp.subtract(entry).abs().compareTo(costMove) <= 0) {
            throw new EntryRiskException("ENTRY_TP1_COST: 第一档止盈扣除往返成本后没有正收益");
        }
        BigDecimal equity = sizingEquity(agent);
        if (equity.signum() <= 0 || leverage <= 0 || !Double.isFinite(riskMultiplier)) {
            throw new EntryRiskException("ENTRY_SIZING_INVALID: Agent 净值、杠杆或风险倍率无效");
        }
        BigDecimal multiplier = BigDecimal.valueOf(Math.max(0.1, Math.min(1.0, riskMultiplier)));
        BigDecimal maxNotional = equity.multiply(BigDecimal.valueOf(leverage)).multiply(MARGIN_BUFFER_FACTOR)
                .multiply(multiplier);
        BigDecimal contractNotional = entry.multiply(rules.contractValue());
        BigDecimal maxContracts = rules.floorToLot(maxNotional.divide(contractNotional, 24, RoundingMode.DOWN));
        if (maxContracts.compareTo(rules.minSize()) < 0) {
            throw new EntryRiskException("ENTRY_RISK_MIN_SIZE: 可用保证金与风险倍率折算后不足最小张数");
        }
        return new Plan(entry, stop, tp, maxContracts, longSide, policy, suggestedPct);
    }

    private static BigDecimal tick(BigDecimal value, BigDecimal tick, boolean roundUp) {
        return value.divide(tick, 0, roundUp ? RoundingMode.CEILING : RoundingMode.FLOOR).multiply(tick);
    }

    record Book(BigDecimal entry, BigDecimal contracts, long timestamp, BigDecimal makerPrice) {
        Book(BigDecimal entry, BigDecimal contracts, long timestamp) {
            this(entry, contracts, timestamp, entry);
        }
        void requireFresh() { requireFreshTimestamp(timestamp, "ENTRY_BOOK_STALE"); }
    }

    static Book book(OkxRestClient rest, String symbol, boolean longSide, BigDecimal slippagePct) {
        JsonNode rows = read("ENTRY_BOOK_UNKNOWN", () -> rest.publicGet(
                "/api/v5/market/books?instId=" + OkxRestClient.encode(symbol) + "&sz=50"));
        JsonNode row = rows.path(0);
        // The V5 books response is scoped by its request and need not echo instId.
        if (rows.size() != 1 || row.has("instId") && !symbol.equals(row.path("instId").asText())) {
            throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 委托簿与请求不匹配");
        }
        JsonNode side = row.path(longSide ? "asks" : "bids");
        BigDecimal best = null;
        BigDecimal depth = BigDecimal.ZERO;
        BigDecimal previous = null;
        for (JsonNode level : side) {
            BigDecimal price;
            BigDecimal quantity;
            try {
                price = new BigDecimal(level.path(0).asText(""));
                quantity = new BigDecimal(level.path(1).asText(""));
            } catch (NumberFormatException ex) {
                throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 报价或张数无效");
            }
            if (price.signum() <= 0 || quantity.signum() <= 0 || previous != null
                    && (longSide ? price.compareTo(previous) <= 0 : price.compareTo(previous) >= 0)) {
                throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 委托簿价格或顺序无效");
            }
            if (best == null) best = price;
            if (price.subtract(best).abs().compareTo(best.multiply(slippagePct.movePointLeft(2))) > 0) break;
            depth = depth.add(quantity);
            previous = price;
        }
        if (best == null) throw new EntryRiskException("ENTRY_BOOK_UNKNOWN: 当前方向没有可成交报价");
        BigDecimal makerPrice = best;
        JsonNode passiveSide = row.path(longSide ? "bids" : "asks");
        if (passiveSide.isArray() && !passiveSide.isEmpty()) {
            try {
                BigDecimal passiveBest = new BigDecimal(passiveSide.get(0).path(0).asText(""));
                if (passiveBest.signum() > 0) makerPrice = passiveBest;
            } catch (NumberFormatException ignored) {
                // fallback to best
            }
        }
        var book = new Book(best, depth, row.path("ts").asLong(0), makerPrice);
        book.requireFresh();
        return book;
    }

    static void requireFreshTimestamp(long timestamp, String reason) {
        long now = System.currentTimeMillis();
        if (timestamp < now - 10_000 || timestamp > now + 2_000) {
            throw new EntryRiskException(reason + ": 价格时间戳缺失或已过期");
        }
    }

    record Mark(BigDecimal price, long timestamp) {
        void requireFresh() {
            requireFreshTimestamp(timestamp, "ENTRY_MARK_STALE");
        }
    }

    static Mark mark(OkxRestClient rest, String symbol) {
        JsonNode rows = read("ENTRY_MARK_UNKNOWN", () -> rest.publicGet(
                "/api/v5/public/mark-price?instType=SWAP&instId=" + OkxRestClient.encode(symbol)));
        JsonNode row = rows.path(0);
        if (rows.size() != 1 || !symbol.equals(row.path("instId").asText())) {
            throw new EntryRiskException("ENTRY_MARK_UNKNOWN: 无法确认合约标记价格");
        }
        Mark mark = new Mark(number(row, "markPx", "ENTRY_MARK_UNKNOWN"), row.path("ts").asLong(0));
        if (mark.price().signum() <= 0) throw new EntryRiskException("ENTRY_MARK_UNKNOWN: 标记价格无效");
        mark.requireFresh();
        return mark;
    }

    static void requireFlat(OkxRestClient rest, String symbol, OkxPositionMode mode) {
        String id = OkxRestClient.encode(symbol);
        // Conditional/oco are the only types which OKX allows together in a single request.
        for (String types : List.of("conditional,oco", "trigger", "move_order_stop", "chase", "iceberg", "twap", "smart_iceberg")) {
            requireNoOpeningAlgos(rest, symbol, mode, types);
        }
        // A formerly pending trigger may have turned into an ordinary order/position during those reads.
        JsonNode positions = read("ENTRY_POSITION_UNKNOWN", () -> rest.privateGet("/api/v5/account/positions?instId=" + id));
        for (JsonNode row : positions) {
            if (!symbol.equals(row.path("instId").asText()) || number(row, "pos", "ENTRY_POSITION_UNKNOWN").signum() != 0) {
                throw new EntryRiskException("ENTRY_EXISTING_POSITION: 当前合约已有持仓或结果不匹配，无法估算独立新仓强平价");
            }
        }
        JsonNode open = read("ENTRY_ORDERS_UNKNOWN", () -> rest.privateGet("/api/v5/trade/orders-pending?instId=" + id));
        if (!open.isEmpty()) throw new EntryRiskException("ENTRY_OPEN_ORDERS: 合约尚有未完成委托，新增仓位风险不确定");
    }

    private static void requireNoOpeningAlgos(OkxRestClient rest, String symbol, OkxPositionMode mode, String types) {
        String path = "/api/v5/trade/orders-algo-pending?instType=SWAP&instId=" + OkxRestClient.encode(symbol)
                + "&ordType=" + OkxRestClient.encode(types) + "&limit=100";
        Set<String> expectedTypes = Set.of(types.split(","));
        Set<String> cursors = new HashSet<>();
        String after = "";
        for (int page = 0; page < 10; page++) {
            String request = after.isEmpty() ? path : path + "&after=" + OkxRestClient.encode(after);
            JsonNode rows = read("ENTRY_ALGO_UNKNOWN", () -> rest.privateGet(request));
            for (JsonNode row : rows) {
                String type = row.path("ordType").asText("");
                String side = row.path("side").asText("");
                String posSide = row.path("posSide").asText("");
                if (!symbol.equals(row.path("instId").asText()) || !"SWAP".equals(row.path("instType").asText())
                        || !expectedTypes.contains(type) || !Set.of("buy", "sell").contains(side))
                    throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 条件委托身份或方向不确定");
                boolean closing = mode == OkxPositionMode.NET
                        ? "net".equals(posSide) && "true".equals(row.path("reduceOnly").asText())
                        : "long".equals(posSide) && "sell".equals(side) || "short".equals(posSide) && "buy".equals(side);
                if (!closing) throw new EntryRiskException("ENTRY_PENDING_ALGO: 当前合约尚有可能增加仓位的 " + type + " 委托");
            }
            if (rows.size() < 100) return;
            after = rows.path(rows.size() - 1).path("algoId").asText("");
            if (after.isBlank() || !cursors.add(after)) break;
        }
        throw new EntryRiskException("ENTRY_ALGO_UNKNOWN: 未能确认完整的条件委托分页");
    }

    record Tier(BigDecimal mmr, BigDecimal maxLeverage) {}

    static Tier tier(OkxRestClient rest, String symbol, BigDecimal quantity) {
        String family = symbol.substring(0, symbol.length() - "-SWAP".length());
        JsonNode rows = read("ENTRY_TIER_UNKNOWN", () -> rest.publicGet(
                "/api/v5/public/position-tiers?instType=SWAP&tdMode=isolated&instFamily=" + OkxRestClient.encode(family)));
        Tier chosen = null;
        for (JsonNode row : rows) {
            if (!family.equals(row.path("instFamily").asText())) continue;
            BigDecimal min = number(row, "minSz", "ENTRY_TIER_UNKNOWN");
            BigDecimal max = number(row, "maxSz", "ENTRY_TIER_UNKNOWN");
            if (min.signum() < 0 || max.compareTo(min) <= 0) throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 档位边界无效");
            if (quantity.compareTo(min) < 0 || quantity.compareTo(max) > 0) continue;
            BigDecimal mmr = number(row, "mmr", "ENTRY_TIER_UNKNOWN");
            BigDecimal maxLev = number(row, "maxLever", "ENTRY_TIER_UNKNOWN");
            if (mmr.signum() <= 0 || mmr.compareTo(ONE) >= 0 || maxLev.signum() <= 0) {
                throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 维持保证金率或最大杠杆无效");
            }
            // When two inclusive boundaries touch, apply the more conservative of both tiers.
            chosen = chosen == null ? new Tier(mmr, maxLev) : new Tier(chosen.mmr().max(mmr), chosen.maxLeverage().min(maxLev));
        }
        if (chosen == null) throw new EntryRiskException("ENTRY_TIER_UNKNOWN: 交易所未提供覆盖本次张数的逐仓档位");
        return chosen;
    }

    /**
     * OKX Forced liquidation FAQ, USDT-margined futures. With contracts and face value divided out,
     * use the lower of the adverse fill and current mark divided by leverage for initial collateral.
     * Deduct the entry fee there and use MMR + taker on close.
     * Use adverse modeled entry slippage for each side. No extra isolated collateral is assumed.
     */
    static boolean liquidationSafe(Plan plan, int leverage, Tier tier, Mark mark) {
        if (leverage < 1 || tier.maxLeverage().compareTo(BigDecimal.valueOf(leverage)) < 0) return false;
        BigDecimal fee = plan.policy().feePct().movePointLeft(2);
        BigDecimal slip = plan.policy().slipPct().movePointLeft(2);
        boolean longSide = plan.longSide();
        BigDecimal fill = plan.entry().multiply(longSide ? ONE.add(slip) : ONE.subtract(slip));
        BigDecimal collateral = fill.min(mark.price()).divide(BigDecimal.valueOf(leverage), 24, RoundingMode.DOWN).subtract(fill.multiply(fee));
        BigDecimal closeRate = tier.mmr().add(fee);
        if (collateral.signum() <= 0 || fill.signum() <= 0 || closeRate.compareTo(ONE) >= 0) return false;
        BigDecimal liquidation = longSide
                ? fill.subtract(collateral).divide(ONE.subtract(closeRate), 24, RoundingMode.CEILING)
                : fill.add(collateral).divide(ONE.add(closeRate), 24, RoundingMode.FLOOR);
        BigDecimal buffer = plan.entry().multiply(plan.policy().liquidationBufferPct().movePointLeft(2));
        BigDecimal stopDistance = longSide ? plan.stop().subtract(liquidation) : liquidation.subtract(plan.stop());
        BigDecimal markDistance = longSide ? mark.price().subtract(liquidation) : liquidation.subtract(mark.price());
        boolean stopArmed = longSide ? mark.price().compareTo(plan.stop()) > 0 : mark.price().compareTo(plan.stop()) < 0;
        mark.requireFresh();
        return stopArmed && stopDistance.signum() > 0 && stopDistance.compareTo(buffer) >= 0
                && markDistance.signum() > 0 && markDistance.compareTo(buffer) >= 0;
    }

    private static BigDecimal number(JsonNode row, String field, String reason) {
        try {
            return new BigDecimal(row.path(field).asText(""));
        } catch (NumberFormatException ex) {
            throw new EntryRiskException(reason + ": 交易所缺少有效字段 " + field);
        }
    }

    private static JsonNode read(String reason, Supplier<JsonNode> request) {
        JsonNode root;
        try {
            root = request.get();
        } catch (RuntimeException ex) {
            throw new EntryRiskException(reason + ": 读取交易所风控数据失败", ex);
        }
        if (root == null || !"0".equals(root.path("code").asText()) || !root.path("data").isArray()) {
            throw new EntryRiskException(reason + ": 交易所风控响应无效");
        }
        return root.path("data");
    }
}

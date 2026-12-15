package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.okxtrade.OkxPositionModeProvider;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.okxtrade.TradingOperationContext;
import com.example.quant.okxtrade.TradingOperationType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A persisted intent spans placement, lost acknowledgements and partial fills. */
final class SingleSymbolLiveEntry {
    record Intent(String id, String symbol, String side, int leverage, BigDecimal size,
                  BigDecimal price, BigDecimal tp, BigDecimal sl, String model, String reason,
                  SingleSymbolAiAdvisor.Signal signal, String exitPolicyJson, String exchangeMode,
                  long bookTime, long markTime, BigDecimal makerPrice) {
        Intent(String id, String symbol, String side, int leverage, BigDecimal size, BigDecimal price,
               BigDecimal tp, BigDecimal sl, String model, String reason, SingleSymbolAiAdvisor.Signal signal,
               String exitPolicyJson, String exchangeMode) {
            this(id, symbol, side, leverage, size, price, tp, sl, model, reason, signal, exitPolicyJson,
                    exchangeMode, 0, 0, null);
        }
        Intent(String id, String symbol, String side, int leverage, BigDecimal size, BigDecimal price,
               BigDecimal tp, BigDecimal sl, String model, String reason, SingleSymbolAiAdvisor.Signal signal, String exitPolicyJson) {
            this(id, symbol, side, leverage, size, price, tp, sl, model, reason, signal, exitPolicyJson, null);
        }
        Intent(String id, String symbol, String side, int leverage, BigDecimal size, BigDecimal price,
               BigDecimal tp, BigDecimal sl, String model, String reason, SingleSymbolAiAdvisor.Signal signal) {
            this(id, symbol, side, leverage, size, price, tp, sl, model, reason, signal, null);
        }
    }
    record Fill(Intent intent, String orderId, BigDecimal quantity, BigDecimal price, boolean terminal) {}

    private final ExitPolicyResolver policies;
    private final OkxRestClient rest;
    private final OkxOrderGateway gateway;
    private final OkxPositionModeProvider modes;
    private final TradingAgentRepository agents;
    private final ObjectMapper mapper;
    private BigDecimal singleLossRate = BigDecimal.ONE.movePointLeft(2);

    void configureSingleLossRate(BigDecimal rate) {
        singleLossRate = rate;
    }

    SingleSymbolLiveEntry(OkxRestClient rest, OkxOrderGateway gateway, OkxPositionModeProvider modes,
                          TradingAgentRepository agents, ObjectMapper mapper) {
        this(rest, gateway, modes, agents, mapper, new ExitPolicyResolver());
    }

    SingleSymbolLiveEntry(OkxRestClient rest, OkxOrderGateway gateway, OkxPositionModeProvider modes,
                          TradingAgentRepository agents, ObjectMapper mapper, ExitPolicyResolver policies) {
        this.policies = policies;
        this.rest = rest;
        this.gateway = gateway;
        this.modes = modes;
        this.agents = agents;
        this.mapper = mapper;
    }

    Intent pending(TradingAgentEntity agent) {
        if (agent.getPendingEntryJson() == null) return null;
        try {
            return mapper.readValue(agent.getPendingEntryJson(), Intent.class);
        } catch (Exception ex) {
            throw new IllegalStateException("待对账开仓记录无法读取", ex);
        }
    }

    ExitPolicy policyFor(TradingAgentEntity agent, String symbol) {
        return policies.describeForAccount(agent, symbol).policy();
    }

    Fill open(TradingAgentEntity agent, String symbol, String side, BigDecimal budget, BigDecimal reference,
              BigDecimal suggestedStop, ExitPolicy policy, String model, String reason, SingleSymbolAiAdvisor.Signal signal,
              OkxInstrumentRules rules, List<Integer> leverageTiers) {
        return open(agent, symbol, side, budget, reference, suggestedStop, policy, model, reason, signal, rules, leverageTiers, false);
    }

    Fill open(TradingAgentEntity agent, String symbol, String side, BigDecimal budget, BigDecimal reference,
              BigDecimal suggestedStop, ExitPolicy policy, String model, String reason, SingleSymbolAiAdvisor.Signal signal,
              OkxInstrumentRules rules, List<Integer> leverageTiers, boolean preferMaker) {
        // Include stopped agents: an ambiguous submission still consumes wallet capacity.
        boolean reserved = agents.findByUserNameOrderByUpdatedAtDesc(agent.getUserName()).stream()
                .anyMatch(other -> !agent.getId().equals(other.getId()) && other.getPendingEntryJson() != null);
        if (reserved) throw new IllegalStateException("账户有其他待对账开仓单");
        String exchangeMode = FixedSymbolExchangeScope.capture(rest.tradingMode());
        OkxPositionMode mode = modes.positionMode();
        if (mode == null) throw new IllegalStateException("持仓模式不可用");
        BigDecimal fee = policy.feePct().movePointLeft(2);
        tiers: for (int leverage : leverageTiers) {
            boolean leverageConfirmed = false;
            BigDecimal previousSize = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                JsonNode balance = requireSuccess(rest.privateGet("/api/v5/account/balance")).path("data").path(0);
                BigDecimal available = spendableUsdt(balance);
                BigDecimal equity;
                try {
                    equity = decimal(balance, "totalEq");
                } catch (NumberFormatException ex) {
                    throw new EntryRiskException("ENTRY_EQUITY_UNKNOWN: 账户净值无法确认", ex);
                }
                if (equity.signum() <= 0) throw new EntryRiskException("ENTRY_EQUITY_UNKNOWN: 账户净值非正");
                JsonNode limits = rest.privateGet("/api/v5/account/max-size?instId=" + OkxRestClient.encode(symbol)
                        + "&tdMode=isolated&leverage=" + leverage);
                JsonNode row = requireSuccess(limits).path("data").path(0);
                if (!symbol.equals(row.path("instId").asText())) throw new IllegalStateException("交易所限额合约不匹配");
                BigDecimal max = decimal(row, side.equals("long") ? "maxBuy" : "maxSell");
                SingleSymbolEntryRisk.requireFlat(rest, symbol, mode);
                var book = SingleSymbolEntryRisk.book(rest, symbol, "long".equals(side), policy.slipPct());
                SingleSymbolEntryRisk.Plan plan;
                try {
                    plan = SingleSymbolEntryRisk.plan(agent, symbol, side, book.entry(), rules, policy,
                            reference, suggestedStop, leverage);
                } catch (ExitPolicyResolver.LeveragePolicyConflict conflict) {
                    if (leverage != leverageTiers.get(leverageTiers.size() - 1)) continue tiers;
                    throw conflict;
                }
                BigDecimal lossCap = SingleSymbolEntryRisk.lossLimitedSize(agent, equity, singleLossRate, plan, rules);
                BigDecimal size = size(rules, budget, available, book.entry(), leverage, fee,
                        max.min(plan.maxContracts()).min(book.contracts()).min(lossCap));
                if (previousSize != null) {
                    size = size.min(rules.floorToLot(previousSize.multiply(new BigDecimal("0.98"))))
                            .min(previousSize.subtract(rules.lotSize()));
                }
                if (size.compareTo(rules.minSize()) < 0) throw new EntryRiskException("ENTRY_MIN_SIZE: 可用余额、方向限额或滑点内深度低于最小张数");
                var tier = SingleSymbolEntryRisk.tier(rest, symbol, size);
                var mark = SingleSymbolEntryRisk.mark(rest, symbol);
                if (!SingleSymbolEntryRisk.liquidationSafe(plan, leverage, tier, mark)) {
                    if (leverage != leverageTiers.get(leverageTiers.size() - 1)) continue tiers;
                    throw new EntryRiskException("ENTRY_LIQUIDATION_BUFFER: 强平缓冲或档位杠杆不足，lever=" + leverage
                            + " size=" + size + " mmr=" + tier.mmr() + " entry=" + plan.entry() + " stop=" + plan.stop()
                            + " mark=" + mark.price() + " bufferPct=" + policy.liquidationBufferPct());
                }
                String id = "SS" + UUID.randomUUID().toString().replace("-", "").substring(0, 28);
                String riskReason = String.format("建议R=%s%%，成本底线=%s%%，生效R=%s%%；%s",
                        plan.suggestedPct().setScale(5, RoundingMode.HALF_UP),
                        policy.minimumRiskFraction().movePointRight(2).stripTrailingZeros().toPlainString(),
                        plan.policy().rPct().setScale(5, RoundingMode.HALF_UP), reason);
                if (leverage >= 25 && !ExitPolicyResolver.overrides(agent).keySet().containsAll(
                        List.of("tp1R", "tp2R", "tp3R", "stage1LockR", "stage2LockR"))) {
                    riskReason = "杠杆" + leverage + "x止盈按ROE校准；" + riskReason;
                }
                BigDecimal makerPx = preferMaker && book.makerPrice() != null && book.makerPrice().signum() > 0
                        ? rules.normalizePrice(book.makerPrice()) : null;
                boolean useMaker = makerPx != null && makerPx.signum() > 0;
                Intent intent = new Intent(id, symbol, side, leverage, size, plan.entry(), plan.firstTarget(), plan.stop(),
                        model, riskReason, signal, plan.policy().toJson(), exchangeMode,
                        book.timestamp(), mark.timestamp(), useMaker ? makerPx : null);
                if (!leverageConfirmed) {
                    try {
                        confirmLeverage(symbol, side, mode, leverage);
                        leverageConfirmed = true;
                    } catch (OkxApiRejectedException ex) {
                        if (leverage != leverageTiers.get(leverageTiers.size() - 1)
                                && SingleSymbolRealtimeTradingEngine.isLeverageOrSizeRetryableError(ex.getMessage())) continue tiers;
                        throw ex;
                    }
                }
                book.requireFresh();
                mark.requireFresh();
                try {
                    agent.setPendingEntryJson(mapper.writeValueAsString(intent));
                } catch (Exception ex) {
                    throw new IllegalStateException("开仓意图序列化失败", ex);
                }
                persistIntent(agent);
                try {
                    Map<String, Object> body = new LinkedHashMap<>(Map.of("instId", symbol, "tdMode", "isolated",
                            "side", side.equals("long") ? "buy" : "sell", "ordType", useMaker ? "post_only" : "market",
                            "sz", size.toPlainString(), "clOrdId", id));
                    if (useMaker) {
                        body.put("px", makerPx.toPlainString());
                    }
                    if (mode == OkxPositionMode.LONG_SHORT) body.put("posSide", side);
                    body.put("attachAlgoOrds", List.of(Map.of("attachAlgoClOrdId", "A" + id,
                            "slTriggerPx", intent.sl().toPlainString(), "slTriggerPxType", "mark", "slOrdPx", "-1")));
                    // No order was sent if the market observation aged out during the intent commit.
                    book.requireFresh();
                    mark.requireFresh();
                    JsonNode ack = requireSuccess(gateway.placeOrder(body, new TradingOperationContext(
                            TradingOperationType.OPEN_POSITION, null, symbol, side, "REALTIME_SINGLE_SYMBOL_AGENT_" + agent.getId())));
                    JsonNode first = ack.path("data").path(0);
                    String code = first.path("sCode").asText("");
                    if (!code.isBlank() && !"0".equals(code))
                        throw OkxApiRejectedException.fromResponse(code, "sCode=" + code + " " + first.path("sMsg").asText());
                } catch (EntryRiskException ex) {
                    agent.setPendingEntryJson(null);
                    persistIntent(agent);
                    throw ex;
                } catch (OkxApiRejectedException | OrderNotSubmittedException ex) {
                    agent.setPendingEntryJson(null);
                    persistIntent(agent);
                    if (attempt == 0 && ex instanceof OkxApiRejectedException && ex.getMessage().contains("51008")) {
                        previousSize = size;
                        continue;
                    }
                    if (previousSize == null && ex instanceof OkxApiRejectedException
                            && leverage != leverageTiers.get(leverageTiers.size() - 1)
                            && SingleSymbolRealtimeTradingEngine.isLeverageOrSizeRetryableError(ex.getMessage())) {
                        continue tiers;
                    }
                    throw ex;
                } catch (RuntimeException unknown) {
                    // Reconcile the original ID even if placement returned no acknowledgement.
                }
                return useMaker ? reconcileMaker(intent) : reconcile(intent);
            }
        }
        throw new IllegalStateException("交易所未接受杠杆");
    }

    private void confirmLeverage(String symbol, String side, OkxPositionMode mode, int leverage) {
        Map<String, String> body = new LinkedHashMap<>(Map.of(
                "instId", symbol, "mgnMode", "isolated", "lever", Integer.toString(leverage)));
        if (mode == OkxPositionMode.LONG_SHORT) body.put("posSide", side);
        JsonNode rows = requireSuccess(gateway.setLeverage(body)).path("data");
        JsonNode row = rows.path(0);
        String actualSide = row.path("posSide").asText("");
        String expectedSide = mode == OkxPositionMode.NET ? "net" : side;
        if (!rows.isArray() || rows.size() != 1 || !symbol.equals(row.path("instId").asText())
                || !"isolated".equals(row.path("mgnMode").asText())
                || !(expectedSide.equals(actualSide) || mode == OkxPositionMode.NET && actualSide.isEmpty())
                || !matchesLeverage(row, leverage)) {
            throw new EntryRiskException("ENTRY_LEVERAGE_UNCONFIRMED: 交易所未确认请求的合约、逐仓模式、方向与杠杆");
        }
    }

    private static boolean matchesLeverage(JsonNode row, int leverage) {
        try {
            return decimal(row, "lever").compareTo(BigDecimal.valueOf(leverage)) == 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    static class EntryRiskException extends IllegalStateException {
        EntryRiskException(String message) { super(message); }
        EntryRiskException(String message, Throwable cause) { super(message, cause); }
    }

    static final class IntentPersistenceException extends IllegalStateException {
        IntentPersistenceException(RuntimeException cause) {
            super("开仓意图未能确认写入，需重新读取代理记录", cause);
        }
    }

    private void persistIntent(TradingAgentEntity agent) {
        try {
            agent.setRevision(agents.flushRevision(agent));
        } catch (RuntimeException ex) {
            // Neither a failed transaction nor an uncertain commit permits re-saving this detached snapshot.
            throw new IntentPersistenceException(ex);
        }
    }

    private static BigDecimal spendableUsdt(JsonNode account) {
        String totalAvailable = account.path("availEq").asText("");
        if (!totalAvailable.isBlank() && new BigDecimal(totalAvailable).signum() <= 0) return BigDecimal.ZERO;
        for (JsonNode currency : account.path("details")) {
            if (!"USDT".equals(currency.path("ccy").asText())) continue;
            BigDecimal available = null;
            for (String field : List.of("availBal", "availEq")) {
                String reported = currency.path(field).asText("");
                if (reported.isBlank()) continue;
                BigDecimal limit = new BigDecimal(reported);
                available = available == null ? limit : available.min(limit);
            }
            if (available != null) return available.max(BigDecimal.ZERO);
        }
        throw new IllegalStateException("账户可用 USDT 未知");
    }

    static BigDecimal size(OkxInstrumentRules rules, BigDecimal budget, BigDecimal available, BigDecimal price,
                           int leverage, BigDecimal feeRate, BigDecimal directionalMax) {
        BigDecimal lever = BigDecimal.valueOf(leverage);
        BigDecimal notional = budget.min(available).multiply(new BigDecimal("0.98")).multiply(lever)
                .divide(BigDecimal.ONE.add(feeRate.multiply(lever)), 16, RoundingMode.DOWN);
        BigDecimal perContract = rules.contractValueInQuoteCurrencyForAudit()
                ? rules.contractValue() : rules.contractValue().multiply(price);
        BigDecimal size = rules.floorToLot(notional.divide(perContract, 16, RoundingMode.DOWN).min(directionalMax));
        return size.compareTo(rules.minSize()) < 0 ? BigDecimal.ZERO : rules.capToMaxMarketSize(size);
    }

    /**
     * 震荡/过渡市 POST_ONLY Maker 挂单对账：轮询等待最多 10 秒，未完全成交则撤单并回读最终成交量。
     */
    Fill reconcileMaker(Intent intent) {
        if (intent.exitPolicyJson() != null)
            FixedSymbolExchangeScope.requireMatch(intent.exitPolicyJson(), intent.exchangeMode(), rest.tradingMode());
        Map<String, String> key = Map.of("instId", intent.symbol(), "clOrdId", intent.id());
        for (int i = 0; i < 10; i++) {
            JsonNode row = requireSuccess(gateway.queryOrder(key)).path("data").path(0);
            if (!intent.id().equals(row.path("clOrdId").asText()) || !intent.symbol().equals(row.path("instId").asText())
                    || row.path("ordId").asText("").isBlank()) {
                sleepQuietly(1000L);
                continue;
            }
            String state = row.path("state").asText();
            boolean terminal = List.of("filled", "canceled", "mmp_canceled").contains(state);
            BigDecimal filled = decimal(row, "accFillSz");
            if (terminal) {
                BigDecimal price = filled.signum() > 0 ? decimal(row, "avgPx") : BigDecimal.ZERO;
                return new Fill(intent, row.path("ordId").asText(), filled, price, true);
            }
            sleepQuietly(1000L);
        }
        try {
            gateway.cancelOrder(Map.of("instId", intent.symbol(), "clOrdId", intent.id()));
        } catch (RuntimeException ignored) {
            // Order may have just filled right before cancel; final query below confirms truth.
        }
        sleepQuietly(300L);
        return reconcile(intent);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    Fill reconcile(Intent intent) {
        if (intent.exitPolicyJson() != null)
            FixedSymbolExchangeScope.requireMatch(intent.exitPolicyJson(), intent.exchangeMode(), rest.tradingMode());
        Map<String, String> key = Map.of("instId", intent.symbol(), "clOrdId", intent.id());
        JsonNode row = requireSuccess(gateway.queryOrder(key)).path("data").path(0);
        if (!intent.id().equals(row.path("clOrdId").asText()) || !intent.symbol().equals(row.path("instId").asText())
                || row.path("ordId").asText("").isBlank()) throw new IllegalStateException("等待精确开仓订单对账");
        String state = row.path("state").asText();
        boolean terminal = List.of("filled", "canceled", "mmp_canceled").contains(state);
        BigDecimal filled = decimal(row, "accFillSz");
        if (filled.signum() < 0 || filled.compareTo(intent.size()) > 0) throw new IllegalStateException("开仓成交张数异常");
        if (!terminal && filled.signum() <= 0) throw new IllegalStateException("等待开仓订单成交");
        BigDecimal price = filled.signum() > 0 ? decimal(row, "avgPx") : BigDecimal.ZERO;
        if (filled.signum() > 0 && price.signum() <= 0) throw new IllegalStateException("开仓均价未确认");
        return new Fill(intent, row.path("ordId").asText(), filled, price, terminal);
    }

    private static BigDecimal decimal(JsonNode row, String name) {
        return new BigDecimal(row.path(name).asText(""));
    }

    private static JsonNode requireSuccess(JsonNode response) {
        if (response == null || response.path("code").asText("").isBlank()) throw new IllegalStateException("OKX 返回状态未知");
        if (!"0".equals(response.path("code").asText())) {
            JsonNode item = response.path("data").path(0);
            throw OkxApiRejectedException.fromResponse(response, "code=" + response.path("code").asText() +
                    " sCode=" + item.path("sCode").asText() + " " + response.path("msg").asText() + " " + item.path("sMsg").asText());
        }
        return response;
    }
}

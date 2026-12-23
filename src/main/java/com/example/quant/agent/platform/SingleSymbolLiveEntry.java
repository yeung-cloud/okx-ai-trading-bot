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

    /** Only the agent's own budget can justify a pause. A wallet cap applies to this attempt alone. */
    record MarginBudget(BigDecimal fixed, BigDecimal usable) {
        MarginBudget {
            usable = fixed.min(usable).max(BigDecimal.ZERO);
        }

        void requireMinimum(OkxInstrumentRules rules, BigDecimal price, int leverage, BigDecimal fee) {
            BigDecimal minimum = rules.minSize().divide(rules.lotSize(), 0, RoundingMode.UP).multiply(rules.lotSize());
            BigDecimal notional = minimum.multiply(rules.contractValue());
            if (!rules.contractValueInQuoteCurrencyForAudit()) notional = notional.multiply(price);
            BigDecimal lever = BigDecimal.valueOf(leverage);
            BigDecimal cost = notional.multiply(BigDecimal.ONE.add(fee.multiply(lever)));
            BigDecimal capacity = lever.multiply(FEE_BUFFER_FACTOR);
            // Compare before rounding to cents for display. Exchange size caps stay in size().
            if (fixed.multiply(capacity).compareTo(cost) < 0)
                throw new BelowMinimumMargin(cost.divide(capacity, 2, RoundingMode.UP));
        }
    }

    private static final BigDecimal FEE_BUFFER_FACTOR = new BigDecimal("0.98");
    private static final long MAKER_LIFETIME_MS = 10_000;
    private static final long MAKER_POLL_MS = 1_000;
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
        return open(agent, symbol, side, budget, reference, suggestedStop, policy, model, reason, signal, rules,
                leverageTiers, preferMaker, null);
    }

    Fill open(TradingAgentEntity agent, String symbol, String side, BigDecimal budget, BigDecimal reference,
              BigDecimal suggestedStop, ExitPolicy policy, String model, String reason, SingleSymbolAiAdvisor.Signal signal,
              OkxInstrumentRules rules, List<Integer> leverageTiers, boolean preferMaker,
              SingleSymbolEntryRisk.SignalWindow window) {
        return open(agent, symbol, side, new MarginBudget(budget, budget), reference, suggestedStop, policy,
                model, reason, signal, rules, leverageTiers, preferMaker, window);
    }

    Fill open(TradingAgentEntity agent, String symbol, String side, MarginBudget budget, BigDecimal reference,
              BigDecimal suggestedStop, ExitPolicy policy, String model, String reason, SingleSymbolAiAdvisor.Signal signal,
              OkxInstrumentRules rules, List<Integer> leverageTiers, boolean preferMaker,
              SingleSymbolEntryRisk.SignalWindow window) {
        if (window != null) window.requireUnexpired();
        // Include stopped agents: an ambiguous submission still consumes wallet capacity.
        boolean reserved = agents.findByUserNameOrderByUpdatedAtDesc(agent.getUserName()).stream()
                .anyMatch(other -> !agent.getId().equals(other.getId()) && other.getPendingEntryJson() != null);
        if (reserved) throw new IllegalStateException("账户有其他待对账开仓单");
        String exchangeMode = FixedSymbolExchangeScope.capture(rest.tradingMode());
        OkxPositionMode mode = SingleSymbolEntryRisk.preflight(window,modes::positionMode);
        if (mode == null) throw new IllegalStateException("持仓模式不可用");
        BigDecimal fee = policy.feePct().movePointLeft(2);
        tiers: for (int leverage : leverageTiers) {
            boolean leverageConfirmed = false;
            BigDecimal previousSize = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                var wallet = SingleSymbolEntryRisk.readPair("risk_wallet", window,
                        () -> rest.privateGet("/api/v5/account/balance"),
                        () -> rest.privateGet("/api/v5/account/max-size?instId=" + OkxRestClient.encode(symbol)
                                + "&tdMode=isolated&leverage=" + leverage));
                if (window != null) window.requireUnexpired();
                JsonNode balance = requireSuccess(wallet.first()).path("data").path(0);
                BigDecimal available = spendableUsdt(balance);
                BigDecimal equity;
                try {
                    equity = decimal(balance, "totalEq");
                } catch (NumberFormatException ex) {
                    throw new EntryRiskException("ENTRY_EQUITY_UNKNOWN: 账户净值无法确认", ex);
                }
                if (equity.signum() <= 0) throw new EntryRiskException("ENTRY_EQUITY_UNKNOWN: 账户净值非正");
                JsonNode row = requireSuccess(wallet.second()).path("data").path(0);
                if (!symbol.equals(row.path("instId").asText())) throw new IllegalStateException("交易所限额合约不匹配");
                BigDecimal max = decimal(row, side.equals("long") ? "maxBuy" : "maxSell");
                SingleSymbolEntryRisk.requireFlat(rest, symbol, mode, window);
                if (window != null) window.requireUnexpired();
                var quote = SingleSymbolEntryRisk.quote(rest, symbol, "long".equals(side), policy.slipPct(), window);
                var book = quote.book();
                BigDecimal makerPx = preferMaker && book.makerPrice() != null && book.makerPrice().signum() > 0
                        ? rules.normalizePrice(book.makerPrice()) : null;
                boolean useMaker = makerPx != null && makerPx.signum() > 0;
                // The attached stop, loss budget and persisted intent must share the actual post-only limit.
                BigDecimal orderPrice = useMaker ? makerPx : book.entry();
                if (window != null) window.requireCurrent(reference, orderPrice);
                // A retry after an exchange rejection must not pause the agent at a lower leverage.
                if (attempt == 0 && leverage == leverageTiers.get(0)) {
                    budget.requireMinimum(rules, orderPrice, leverage, fee);
                }
                SingleSymbolEntryRisk.Plan plan;
                try {
                    plan = SingleSymbolEntryRisk.plan(agent, symbol, side, orderPrice, rules, policy,
                            reference, suggestedStop, leverage);
                } catch (ExitPolicyResolver.LeveragePolicyConflict conflict) {
                    if (leverage != leverageTiers.get(leverageTiers.size() - 1)) continue tiers;
                    throw conflict;
                }
                BigDecimal lossCap = SingleSymbolEntryRisk.lossLimitedSize(agent, equity, singleLossRate, plan, rules);
                BigDecimal size = size(rules, budget.usable(), available, plan.entry(), leverage, fee,
                        max.min(plan.maxContracts()).min(book.contracts()).min(lossCap));
                if (previousSize != null) {
                    size = size.min(rules.floorToLot(previousSize.multiply(new BigDecimal("0.98"))))
                            .min(previousSize.subtract(rules.lotSize()));
                }
                if (size.compareTo(rules.minSize()) < 0) throw new EntryRiskException("ENTRY_MIN_SIZE: 可用余额、方向限额或滑点内深度低于最小张数");
                var prices = quote.prices().apply(size);
                if (window != null) window.requireUnexpired();
                var tier = prices.first();
                var mark = prices.second();
                if (!SingleSymbolEntryRisk.liquidationSafe(plan, leverage, tier, mark)) {
                    if (leverage != leverageTiers.get(leverageTiers.size() - 1)) continue tiers;
                    throw new EntryRiskException("ENTRY_LIQUIDATION_BUFFER: 强平缓冲或档位杠杆不足，lever=" + leverage
                            + " size=" + size + " mmr=" + tier.mmr() + " entry=" + plan.entry() + " stop=" + plan.stop()
                            + " mark=" + mark.price() + " bufferPct=" + policy.liquidationBufferPct());
                }
                var depth = new SingleSymbolBookConfirmation(window,rules,"long".equals(side),useMaker,
                        reference,size,policy.slipPct(),book);
                depth.verify(rest);
                String id = "SS" + UUID.randomUUID().toString().replace("-", "").substring(0, 28);
                String riskReason = String.format("建议R=%s%%，成本底线=%s%%，生效R=%s%%；%s",
                        plan.suggestedPct().setScale(5, RoundingMode.HALF_UP),
                        policy.minimumRiskFraction().movePointRight(2).stripTrailingZeros().toPlainString(),
                        plan.policy().rPct().setScale(5, RoundingMode.HALF_UP), reason);
                if (leverage >= 25 && !ExitPolicyResolver.overrides(agent).keySet().containsAll(
                        List.of("tp1R", "tp2R", "tp3R", "stage1LockR", "stage2LockR"))) {
                    riskReason = "杠杆" + leverage + "x止盈按ROE校准；" + riskReason;
                }
                Intent intent = new Intent(id, symbol, side, leverage, size, plan.entry(), plan.firstTarget(), plan.stop(),
                        model, riskReason, signal, plan.policy().toJson(), exchangeMode,
                        book.timestamp(), mark.timestamp(), useMaker ? makerPx : null);
                if (window != null) window.requireCurrent(reference, orderPrice);
                try {
                    gateway.prepareEntry(id, symbol, side.toUpperCase(java.util.Locale.ROOT), agent.getId(),
                            com.example.quant.agent.journal.DecisionJournal.fields("signalPrice", reference,
                                    "price", plan.entry(), "orderPrice", makerPx, "stop", plan.stop(),
                                    "target", plan.firstTarget(), "size", size, "leverage", leverage,
                                    "equity", equity, "lossCap", lossCap, "depthCap", book.contracts(),
                                    "policy", plan.policy(), "agentVersion", agent.getVersionNo(),
                                    "quoteAt", book.timestamp(), "markAt", mark.timestamp()));
                } catch (RuntimeException ex) {
                    throw new EntryRiskException("JOURNAL_PREPARE_FAILED", ex);
                }
                if (!leverageConfirmed) {
                    if (window != null) window.requireCurrent(reference, orderPrice);
                    depth.verify(rest);
                    long revision = agent.getRevision();
                    try (var ignored = window == null ? null : com.example.quant.okxtrade.EntryObservation
                            .beforeFixedLeverage(symbol, () -> {
                                window.requireSubmission(reference, orderPrice);
                                if (agents.fixedApprovalRevision(agent.getId(),agent.getUserName(),symbol)
                                        .filter(current -> current == revision).isEmpty()) throw new AuthorizationChanged();
                                // Re-check after DB wait, immediately before writing to the transport.
                                book.requireFresh();
                                mark.requireFresh();
                                window.requireSubmission(reference, orderPrice);
                                depth.beforeSend();
                            })) {
                        confirmLeverage(symbol, side, mode, leverage, id);
                        leverageConfirmed = true;
                    } catch (OkxApiRejectedException ex) {
                        if (leverage != leverageTiers.get(leverageTiers.size() - 1)
                                && SingleSymbolRealtimeTradingEngine.isLeverageOrSizeRetryableError(ex.getMessage())) continue tiers;
                        throw ex;
                    }
                }
                book.requireFresh();
                mark.requireFresh();
                if (window != null) window.requireCurrent(reference, orderPrice);
                depth.verify(rest);
                String pendingJson;
                try {
                    pendingJson = mapper.writeValueAsString(intent);
                    agent.setPendingEntryJson(pendingJson);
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
                    if (window != null) window.requireCurrent(reference, orderPrice);
                    depth.verify(rest);
                    var context = TradingOperationContext.of(TradingOperationType.OPEN_POSITION,
                            agent.getUserName(), id, "REALTIME_SINGLE_SYMBOL_AGENT_" + agent.getId()).withDirection(side);
                    if (window != null) {
                        long revision = agent.getRevision();
                        context = context.withSubmissionCheck(() -> {
                            if (agents.fixedExecutionRevision(agent.getId(), agent.getUserName())
                                    .filter(current -> current == revision).isEmpty()) throw new AuthorizationChanged();
                            book.requireFresh();
                            mark.requireFresh();
                            window.requireSubmission(reference, orderPrice);
                            depth.beforeSend();
                        });
                    }
                    // Restrict only pending approval GETs. POST and subsequent reconciliation are independent.
                    var submission = context;
                    JsonNode ack = requireSuccess(SingleSymbolEntryRisk.preflight(window,
                            () -> gateway.placeOrder(body, submission)));
                    JsonNode first = ack.path("data").path(0);
                    String code = first.path("sCode").asText("");
                    if (!code.isBlank() && !"0".equals(code))
                        throw OkxApiRejectedException.fromResponse(code, "sCode=" + code + " " + first.path("sMsg").asText());
                } catch (EntryRiskException ex) {
                    clearUnsentIntent(agent, pendingJson);
                    throw ex;
                } catch (AuthorizationChanged revoked) {
                    clearRevokedIntent(agent, pendingJson);
                    throw revoked;
                } catch (OkxApiRejectedException | OrderNotSubmittedException ex) {
                    clearUnsentIntent(agent, pendingJson);
                    if (ex.getCause() instanceof SingleSymbolEntryRisk.SignalChanged changed) throw changed;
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

    private void confirmLeverage(String symbol, String side, OkxPositionMode mode, int leverage, String id) {
        Map<String, String> body = new LinkedHashMap<>(Map.of(
                "instId", symbol, "mgnMode", "isolated", "lever", Integer.toString(leverage)));
        if (mode == OkxPositionMode.LONG_SHORT) body.put("posSide", side);
        JsonNode rows = requireSuccess(gateway.setEntryLeverage(body, id)).path("data");
        JsonNode row = rows.path(0);
        String actualSide = row.path("posSide").asText("");
        String expectedSide = mode == OkxPositionMode.NET ? "net" : side;
        String itemCode = row.path("sCode").asText("");
        if (!rows.isArray() || rows.size() != 1 || (!itemCode.isBlank() && !"0".equals(itemCode))
                || !symbol.equals(row.path("instId").asText())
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

    static final class BelowMinimumMargin extends EntryRiskException {
        final BigDecimal required;
        BelowMinimumMargin(BigDecimal required) {
            super("ENTRY_MIN_SIZE: 按实际委托价及手续费计算，预算不足最小张数");
            this.required = required;
        }
    }

    static final class AuthorizationChanged extends OrderNotSubmittedException {
        AuthorizationChanged() {
            super("ENTRY_AUTHORIZATION_CHANGED: 代理已暂停或配置已变化，本轮开仓作废", null);
        }
    }

    private void clearUnsentIntent(TradingAgentEntity agent, String pendingJson) {
        if (!pendingJson.equals(agent.getPendingEntryJson())) throw new AuthorizationChanged();
        agent.setPendingEntryJson(null);
        try {
            persistIntent(agent);
        } catch (IntentPersistenceException failed) {
            // A pause can also race an earlier rejection, before the final authorization check runs.
            if (!(failed.getCause() instanceof org.springframework.dao.OptimisticLockingFailureException)) throw failed;
            clearRevokedIntent(agent, pendingJson);
            throw new AuthorizationChanged();
        }
    }

    private void clearRevokedIntent(TradingAgentEntity original, String pendingJson) {
        // A concurrent pause/change owns the newer revision. Clear only this unsent intent.
        try {
            var current = agents.findByIdAndUserName(original.getId(), original.getUserName()).orElse(null);
            if (current != null && (current.getActivePositionSide() == null || current.getActivePositionSide().isBlank())
                    && pendingJson.equals(current.getPendingEntryJson())) {
                current.setPendingEntryJson(null);
                persistIntent(current);
            }
        } catch (IntentPersistenceException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IntentPersistenceException(ex);
        }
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
        BigDecimal notional = budget.min(available).multiply(FEE_BUFFER_FACTOR).multiply(lever)
                .divide(BigDecimal.ONE.add(feeRate.multiply(lever)), 16, RoundingMode.DOWN);
        BigDecimal perContract = rules.contractValueInQuoteCurrencyForAudit()
                ? rules.contractValue() : rules.contractValue().multiply(price);
        BigDecimal size = rules.floorToLot(notional.divide(perContract, 16, RoundingMode.DOWN).min(directionalMax));
        return size.compareTo(rules.minSize()) < 0 ? BigDecimal.ZERO : rules.capToMaxMarketSize(size);
    }

    /** A confirmed live order keeps its durable intent. Let the scheduler wait outside the account lock. */
    static final class MakerPending extends IllegalStateException {
        private final Intent intent;
        private final long nextCheckAtMillis;

        private MakerPending(Intent intent, long nextCheckAtMillis) {
            super("等待 Maker 开仓订单成交");
            this.intent = intent;
            this.nextCheckAtMillis = nextCheckAtMillis;
        }

        Intent intent() { return intent; }
        long nextCheckAtMillis() { return nextCheckAtMillis; }
    }

    static long nextMakerCheckAtMillis(Intent intent) {
        return Math.min(System.currentTimeMillis() + MAKER_POLL_MS, intent.bookTime() + MAKER_LIFETIME_MS);
    }

    Fill reconcileMaker(Intent intent) {
        return reconcile(intent);
    }

    Fill observeMaker(Intent intent) {
        return readFill(intent);
    }

    /** A stop or a verified flat position ends the resting window, even before the maker deadline. */
    Fill cancelMakerForExit(Intent intent, String orderId, BigDecimal alreadyFilled) {
        var observed = observeMaker(intent);
        if (intent.makerPrice() == null || intent.makerPrice().signum() <= 0
                || !observed.orderId().equals(orderId) || alreadyFilled == null
                || observed.quantity().compareTo(alreadyFilled) < 0)
            throw new IllegalStateException("退出前开仓订单归属或累计成交不一致");
        return observed.terminal() ? observed : cancelRemainder(observed);
    }

    Fill reconcile(Intent intent) {
        var fill = readFill(intent);
        if (!fill.terminal() && intent.makerPrice() != null && intent.makerPrice().signum() > 0) {
            // The original persisted quote anchors expiry, including after restart.
            if (intent.bookTime() <= System.currentTimeMillis() - MAKER_LIFETIME_MS) return cancelRemainder(fill);
            // A partial must reach protection on this pass while its remainder stays pending.
            if (fill.quantity().signum() == 0) throw new MakerPending(intent, nextMakerCheckAtMillis(intent));
        }
        return requireFillOrTerminal(fill);
    }

    private Fill cancelRemainder(Fill observed) {
        var intent = observed.intent();
        FixedSymbolExchangeScope.requireMode(intent.exchangeMode(), rest.tradingMode());
        try {
            gateway.cancelOrder(Map.of("instId", intent.symbol(), "clOrdId", intent.id()));
        } catch (RuntimeException uncertain) {
            // A cancellation acknowledgement (or lost reply) cannot tell us the final fill.
        }
        var after = readFill(intent);
        if (!observed.orderId().equals(after.orderId()) || after.quantity().compareTo(observed.quantity()) < 0) {
            throw new IllegalStateException("撤单后开仓回报不一致，等待原单对账");
        }
        return requireFillOrTerminal(after);
    }

    private static Fill requireFillOrTerminal(Fill fill) {
        if (!fill.terminal() && fill.quantity().signum() <= 0) throw new IllegalStateException("等待开仓订单成交");
        return fill;
    }

    private Fill readFill(Intent intent) {
        if (intent.exitPolicyJson() != null || intent.makerPrice() != null)
            FixedSymbolExchangeScope.requireMode(intent.exchangeMode(), rest.tradingMode());
        Map<String, String> key = Map.of("instId", intent.symbol(), "clOrdId", intent.id());
        var rows = requireSuccess(gateway.queryOrder(key)).path("data");
        JsonNode row = rows.path(0);
        String expected = "long".equals(intent.side()) ? "buy" : "sell";
        if (rows.size() != 1 || !intent.id().equals(row.path("clOrdId").asText())
                || !intent.symbol().equals(row.path("instId").asText()) || row.path("ordId").asText("").isBlank()
                || !expected.equals(row.path("side").asText(expected))
                || !List.of("net", intent.side()).contains(row.path("posSide").asText("net"))
                || row.path("reduceOnly").asBoolean(false))
            throw new IllegalStateException("等待精确开仓订单对账");
        String state = row.path("state").asText();
        boolean terminal = List.of("filled", "canceled", "mmp_canceled").contains(state);
        if (!terminal && !"live".equals(state) && !"partially_filled".equals(state)) {
            throw new IllegalStateException("开仓订单状态未知");
        }
        BigDecimal filled = decimal(row, "accFillSz");
        if (filled.signum() < 0 || filled.compareTo(intent.size()) > 0 || ("filled".equals(state) && filled.signum() == 0))
            throw new IllegalStateException("开仓成交张数异常");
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

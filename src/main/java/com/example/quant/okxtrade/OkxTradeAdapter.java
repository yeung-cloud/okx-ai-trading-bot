package com.example.quant.okxtrade;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.agent.execution.TradeOrderRecordService;
import com.example.quant.agent.execution.TradeOrderRecordService.OrderRecordPayload;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.okxtrade.OkxApiRejectedException.DuplicateClientOrderIdException;
import com.example.quant.order.OrderExecutionResult;
import com.example.quant.order.OrderSubmitStatusUnknownException;
import com.example.quant.order.PendingOrder;
import com.example.quant.tradeplan.CanonicalExecutablePlan;
import com.example.quant.tradeplan.CanonicalPlanCompiler;
import com.example.quant.tradeplan.PlanExecutionRisk;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class OkxTradeAdapter {
    private static final Logger log = LoggerFactory.getLogger(OkxTradeAdapter.class);
    private static final String DUPLICATE_CLIENT_ID = "OKX_DUPLICATE_CLORDID_51016";

    private final OkxOrderGateway okxOrderGateway;
    private final TradeOrderRecordService tradeOrderRecordService;
    private final OkxInstrumentRulesProvider instrumentRulesProvider;
    private final OkxPositionModeProvider positionModeProvider;
    private final AgentProperties agentProperties;
    private final TradingMode tradingMode;
    private CanonicalPlanCompiler canonicalPlanCompiler;
    @Autowired private com.example.quant.agent.journal.DecisionJournal journal;

    @Autowired
    public OkxTradeAdapter(OkxOrderGateway okxOrderGateway, TradeOrderRecordService tradeOrderRecordService,
                           OkxInstrumentRulesProvider instrumentRulesProvider,
                           OkxPositionModeProvider positionModeProvider,
                           AgentProperties agentProperties,
                           TradingProperties tradingProperties) {
        this.okxOrderGateway = okxOrderGateway;
        this.tradeOrderRecordService = tradeOrderRecordService;
        this.instrumentRulesProvider = instrumentRulesProvider == null
                ? OkxInstrumentRules::defaultFor
                : instrumentRulesProvider;
        this.positionModeProvider = positionModeProvider == null
                ? () -> OkxPositionMode.LONG_SHORT
                : positionModeProvider;
        this.agentProperties = agentProperties == null ? new AgentProperties() : agentProperties;
        this.tradingMode = tradingProperties == null ? TradingMode.DISABLED : tradingProperties.mode();
    }

    @Autowired(required = false)
    public void setCanonicalPlanCompiler(CanonicalPlanCompiler canonicalPlanCompiler) {
        this.canonicalPlanCompiler = canonicalPlanCompiler;
    }

    public OkxTradeAdapter(OkxOrderGateway okxOrderGateway, TradeOrderRecordService tradeOrderRecordService,
                           OkxInstrumentRulesProvider instrumentRulesProvider,
                           OkxPositionModeProvider positionModeProvider,
                           AgentProperties agentProperties) {
        this(okxOrderGateway, tradeOrderRecordService, instrumentRulesProvider,
                positionModeProvider, agentProperties,
                new TradingProperties(TradingMode.LIVE, true, 120, false));
    }

    public OkxTradeAdapter(OkxOrderGateway okxOrderGateway) {
        this(okxOrderGateway, null, OkxInstrumentRules::defaultFor, () -> OkxPositionMode.LONG_SHORT, new AgentProperties());
    }

    public OkxTradeAdapter(OkxOrderGateway okxOrderGateway, OkxInstrumentRulesProvider instrumentRulesProvider) {
        this(okxOrderGateway, null, instrumentRulesProvider, () -> OkxPositionMode.LONG_SHORT, new AgentProperties());
    }

    public OkxTradeAdapter(OkxOrderGateway okxOrderGateway, OkxInstrumentRulesProvider instrumentRulesProvider,
                           OkxPositionModeProvider positionModeProvider) {
        this(okxOrderGateway, null, instrumentRulesProvider, positionModeProvider, new AgentProperties());
    }

    public OrderExecutionResult placeOrder(PendingOrder order) {
        OkxInstrumentRules rules;
        OkxPositionMode positionMode;
        Map<String, Object> payload;
        OrderRecordPayload entryRecord;
        try {
            requireTradingEnabled();
            rules = instrumentRulesProvider.rules(order.instId());
            if (rules == null) {
                throw new IllegalStateException("无法加载OKX合约规则，禁止下单：" + order.instId());
            }
            if (canonicalPlanCompiler != null) {
                CanonicalExecutablePlan canonicalPlan = order.canonicalExecutablePlan();
                if (canonicalPlan == null
                        || canonicalPlan.status() != CanonicalExecutablePlan.CompilationStatus.ACCEPTED) {
                    throw new IllegalStateException("CANONICAL_PLAN_MISSING");
                }
                if (order.executableContractQuantity() == null
                        || canonicalPlan.entry().executableContractQuantity()
                        .compareTo(order.executableContractQuantity()) != 0) {
                    throw new IllegalStateException("CANONICAL_ENTRY_QUANTITY_MISMATCH");
                }
                if (!canonicalPlanCompiler.matchesSnapshot(canonicalPlan, rules)) {
                    throw new IllegalStateException("CANONICAL_PLAN_RULES_CHANGED");
                }
            }
            positionMode = positionModeProvider.positionMode();
            if (positionMode == null) throw new IllegalStateException("ENTRY_POSITION_MODE_UNKNOWN");
            var checkedPlan = order.canonicalExecutablePlan();
            String clientId = hasText(order.clientOrderId()) ? order.clientOrderId() : clientOrderId(order.id(), "e");
            okxOrderGateway.prepareEntry(clientId, order.instId(), "buy".equals(order.side()) ? "LONG" : "SHORT",
                    null, com.example.quant.agent.journal.DecisionJournal.fields(
                            "pendingId", order.id(), "createdAt", order.createdAt(), "price", order.price(),
                            "stop", order.stopLossPrice(), "target", order.takeProfitPrice(), "leverage", order.leverage(),
                            "size", order.executableContractQuantity(), "canonical", checkedPlan));
            setLeverage(order, rules, positionMode);
            if ("MARKET".equalsIgnoreCase(order.orderType()) && checkedPlan != null && checkedPlan.risk() != null
                    && checkedPlan.risk().quoteTime() != null
                    && !PlanExecutionRisk.isFreshMarketQuote(checkedPlan.risk().quoteTime(), Instant.now())) {
                throw new IllegalStateException("MARKET_EXECUTION_BOOK_STALE");
            }
            payload = orderPayload(order, rules, positionMode);
            entryRecord = entryRecord(order, payload, null);
        } catch (RuntimeException ex) {
            throw new OrderNotSubmittedException("PRE_ORDER_SETUP_FAILED: " + compact(ex.getMessage()), ex);
        }
        log.info("Calling OKX trade order instId={} side={} posSide={} posMode={} ordType={} tdMode={} sz={} px={} clOrdId={}",
                payload.get("instId"), payload.get("side"), payload.getOrDefault("posSide", ""), positionMode,
                payload.get("ordType"),
                payload.get("tdMode"), payload.get("sz"), payload.getOrDefault("px", ""), payload.get("clOrdId"));
        String acceptedOrderId;
        try {
            JsonNode response = okxOrderGateway.placeOrder(payload);
            acceptedOrderId = OrderEvidence.acknowledged(response, payload);
        } catch (DuplicateClientOrderIdException ex) {
            OrderExecutionResult recovered = recoverDuplicateClientId(order, payload, entryRecord);
            if (recovered.submitted()) return recovered;
            throw new OrderSubmitStatusUnknownException(recovered.message(), ex);
        } catch (RuntimeException ex) {
            // A blocked local approval is already retained by the decision journal and pending order.
            // It must not occupy the unique exchange order key for a later, fresh evaluation.
            if (ex instanceof OrderNotSubmittedException) throw ex;
            if (ex instanceof OkxApiRejectedException) {
                recordFailed(order, entryRecord, ex.getMessage());
                throw ex;
            }
            OrderExecutionResult recovered = recoverUncertainSubmit(order, payload, entryRecord, ex);
            if (recovered != null) return recovered;
            throw new OrderSubmitStatusUnknownException(ex.getMessage(), ex);
        }
        log.info("OKX trade order accepted instId={} ordId={} clOrdId={}",
                order.instId(), acceptedOrderId, payload.get("clOrdId"));
        recordAccepted(order, entryRecord.withOkxOrdId(acceptedOrderId));
        return OrderExecutionResult.submitted(acceptedOrderId,
                "入场委托已提交，等待成交确认（以OKX订单状态为准）；计划止损已随单附加");
    }

    /** A successful ACK survives a local order-table failure. Restore only the original exchange
     * order. Never repeat submission, reservations, or any protection state transitions here. */
    public boolean reconcileAcknowledgedEntry(PendingOrder order) {
        if (!tradingMode.writesEnabled() || tradeOrderRecordService == null || !hasText(order.externalOrderId()))
            return false;
        String owner = com.example.quant.auth.AuthUserContext.currentUsername().orElseThrow();
        String client = hasText(order.clientOrderId()) ? order.clientOrderId() : clientOrderId(order.id(),"e");
        if (tradeOrderRecordService.hasAcknowledgedEntry(order, client)) return true;
        return com.example.quant.auth.AuthUserContext.withBoundOkxAccount(owner,
                () -> recoverUnknownSubmitStatus(order).submitted());
    }

    public OrderExecutionResult recoverUnknownSubmitStatus(PendingOrder order) {
        String id = hasText(order.clientOrderId()) ? order.clientOrderId() : clientOrderId(order.id(),"e");
        boolean duplicate = order.rejectReason() != null && order.rejectReason().startsWith(DUPLICATE_CLIENT_ID);
        JsonNode item;
        try {
            item = findOrderByClientOrderId(order, id);
        } catch (IllegalStateException ex) {
            if (!"AMBIGUOUS_ORDER_RECEIPT".equals(ex.getMessage())) throw ex;
            return OrderExecutionResult.unknown("AMBIGUOUS_ORDER_RECEIPT");
        }
        if (item == null) return duplicate ? duplicatePending(order,id,"NOT_FOUND")
                : OrderExecutionResult.unknown("OKX_CLORDID_NOT_FOUND_AFTER_TIMEOUT: " + id);
        Map<String, Object> original = journal == null ? Map.of()
                : journal.submittedOrder(id, order.instId(), order.id().toString());
        if (original.isEmpty()) {
            original = orderPayload(order, instrumentRulesProvider.rules(order.instId()), positionModeProvider.positionMode());
        }
        if (!order.side().equals(original.get("side")) || !order.tdMode().equals(original.get("tdMode"))
                || !order.orderType().equalsIgnoreCase(text(original.get("ordType")))
                || original.containsKey("posSide") && !order.posSide().equals(original.get("posSide"))
                || order.executableContractQuantity() != null && order.executableContractQuantity()
                        .compareTo(new BigDecimal(text(original.get("sz")))) != 0)
            return OrderExecutionResult.unknown("ORDER_RECEIPT_CONFLICT");
        var entry = entryRecord(order, original, null);
        return verifyRecovery(order, original, entry, item, duplicate);
    }

    private OrderExecutionResult recoverDuplicateClientId(PendingOrder order, Map<String, Object> payload,
                                                           OrderRecordPayload entryRecord) {
        String id = text(payload.get("clOrdId"));
        try {
            var response = okxOrderGateway.queryOrder(Map.of("instId",order.instId(),"clOrdId",id));
            return verifyRecovery(order, payload, entryRecord,
                    OrderEvidence.matching(response,order.instId(),null,id), true);
        } catch (RuntimeException ex) {
            return duplicatePending(order, id, isOrderNotFound(ex) ? "NOT_FOUND" : "QUERY_OR_RECORD_FAILED");
        }
    }

    private OrderExecutionResult verifyRecovery(PendingOrder order, Map<String,Object> original,
                                                OrderRecordPayload entry, JsonNode item, boolean duplicate) {
        String difference = OrderEvidence.conflict(item, original, order.createdAt());
        if (difference == null && hasText(order.externalOrderId())
                && !order.externalOrderId().equals(item.path("ordId").asText()))
            difference = "CONFLICT field=ordId";
        if (difference != null) return duplicate ? duplicatePending(order, entry.clOrdId(), difference)
                : OrderExecutionResult.unknown("ORDER_RECEIPT_" + difference);
        var detail = OkxCurrentOrderService.orderDetail(item);
        // Keep the pending order in UNKNOWN until the recovered identity is durably linked.
        if (tradeOrderRecordService != null)
            tradeOrderRecordService.recordRecovered(order, entry.withOkxOrdId(detail.ordId()), detail);
        return recoveredOrder(entry.clOrdId(), detail.ordId(), detail.state(), detail.filledSize());
    }

    private static OrderExecutionResult duplicatePending(PendingOrder order, String clOrdId, String difference) {
        String reason = DUPLICATE_CLIENT_ID + ": " + difference;
        log.warn("{} pendingOrderId={} instId={} clOrdId={}", reason, order.id(), order.instId(), clOrdId);
        return OrderExecutionResult.unknown(reason);
    }

    private static OrderExecutionResult recoveredOrder(String clOrdId, String ordId, String state, BigDecimal filledSize) {
        String message = "OKX clOrdId recovered: clOrdId=" + clOrdId + ", state=" + state;
        if (filledSize.signum() <= 0) return OrderExecutionResult.submitted(ordId, message);
        return "filled".equalsIgnoreCase(state) ? OrderExecutionResult.filled(ordId, message)
                : OrderExecutionResult.partiallyFilled(ordId, message);
    }

    private JsonNode findOrderByClientOrderId(PendingOrder order, String client) {
        String symbol = order.instId();
        try {
            var direct = okxOrderGateway.queryOrder(Map.of("instId",symbol,"clOrdId",client));
            var item = OrderEvidence.matching(direct, symbol, null, client);
            if (item != null) return item;
        } catch (RuntimeException ex) {
            if (!isOrderNotFound(ex)) throw ex;
        }
        var filter = Map.of("instType", "SWAP", "instId", symbol);
        var current = OrderEvidence.matching(okxOrderGateway.currentOrders(filter), symbol, null, client);
        if (current != null) return current;
        var history = new LinkedHashMap<>(filter);
        history.put("clOrdId", client);
        if (order.createdAt() != null) history.put("begin", Long.toString(Math.max(0,order.createdAt().toEpochMilli() - 5000)));
        for (int page = 0; page < 3; page++) {
            var response = okxOrderGateway.queryOrderHistory(Map.copyOf(history));
            var match = OrderEvidence.matching(response, symbol, null, client);
            if (match != null) return match;
            if (response == null || response.path("data").size() < 100) break;
            String cursor = response.path("data").path(99).path("ordId").asText("");
            if (cursor.isBlank() || cursor.equals(history.put("after",cursor))) break;
        }
        // A fill is only a pointer to an order. Its fillSz is neither sz nor accFillSz.
        var fills = okxOrderGateway.fills(filter);
        if (fills == null || !"0".equals(fills.path("code").asText())) return null;
        String id = null;
        for (var fill : fills.path("data")) {
            if (!client.equals(fill.path("clOrdId").asText()) || !symbol.equals(fill.path("instId").asText())) continue;
            String value = fill.path("ordId").asText("");
            if (value.isBlank() || id != null && !id.equals(value)) return null;
            id = value;
        }
        if (id == null) return null;
        try {
            return OrderEvidence.matching(okxOrderGateway.queryOrder(Map.of("instId",symbol,"ordId",id)),
                    symbol,id,client);
        } catch (RuntimeException ex) {
            if (isOrderNotFound(ex)) return null;
            throw ex;
        }
    }

    private static boolean isOrderNotFound(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (hasText(message) && (message.contains("51603")
                    || message.toLowerCase(java.util.Locale.ROOT).contains("order does not exist"))) {
                return true;
            }
        }
        return false;
    }

    private OrderExecutionResult recoverUncertainSubmit(PendingOrder order, Map<String, Object> payload,
                                                       OrderRecordPayload entryRecord, RuntimeException submitFailure) {
        String clOrdId = text(payload.get("clOrdId"));
        if (!hasText(clOrdId)) {
            return null;
        }
        Map<String, String> queryPayload = new LinkedHashMap<>();
        queryPayload.put("instId", order.instId());
        queryPayload.put("clOrdId", clOrdId);
        try {
            JsonNode response = okxOrderGateway.queryOrder(queryPayload);
            var item = OrderEvidence.matching(response,order.instId(),null,clOrdId);
            var recovered = verifyRecovery(order,payload,entryRecord,item,false);
            return recovered.submitted() ? recovered : null;
        } catch (RuntimeException queryEx) {
            submitFailure.addSuppressed(queryEx);
            return null;
        }
    }

    public void settleEntryBeforeClose(PendingOrder order) {
        if (order.submittedAt() != null && !EntryOrderReconciliation.ensureTerminal(okxOrderGateway, order)) {
            throw new IllegalStateException("ENTRY_REMAINDER_UNCONFIRMED");
        }
    }

    public OrderExecutionResult closePosition(String instId, String posSide, String marginMode) {
        return closePosition(instId, posSide, marginMode, null);
    }

    public OrderExecutionResult closePosition(String instId, String posSide, String marginMode, String clOrdId) {
        return closePosition(instId, posSide, marginMode, clOrdId,
                TradingOperationContext.of(TradingOperationType.CLOSE_POSITION,
                        currentUsername(), null, null));
    }

    public OrderExecutionResult closePosition(String instId, String posSide, String marginMode, String clOrdId,
                                              TradingOperationContext context) {
        OkxPositionMode positionMode;
        Map<String, String> payload;
        try {
            requireTradingEnabled();
            if (instId == null || instId.isBlank()) {
                throw new IllegalArgumentException("平仓合约不能为空");
            }
            positionMode = context != null && context.operationType() == TradingOperationType.CLOSE_POSITION
                    ? positionModeProvider.positionModeForClose(posSide, context.positionDirection())
                    : positionModeProvider.positionMode();
            if (positionMode == null) throw new IllegalStateException("CLOSE_POSITION_MODE_UNKNOWN");
            payload = closePositionPayload(instId, posSide, marginMode, positionMode, clOrdId);
        } catch (RuntimeException localFailure) {
            throw new OrderNotSubmittedException("PRE_CLOSE_SETUP_FAILED: " + compact(localFailure.getMessage()), localFailure);
        }
        log.warn("Calling OKX close-position instId={} posSide={} posMode={} mgnMode={} clOrdId={}",
                payload.get("instId"), payload.getOrDefault("posSide", ""), positionMode, payload.get("mgnMode"),
                payload.getOrDefault("clOrdId", ""));
        JsonNode response = okxOrderGateway.closePosition(payload, context);
        String closeId = OkxCloseReceipt.require(response, payload);
        return OrderExecutionResult.submitted(closeId,
                "OKX一键平仓请求已提交：" + instId + " " + payload.getOrDefault("posSide", "net")
                        + "。请在OKX当前委托/持仓确认最终成交。");
    }

    private void requireTradingEnabled() {
        if (!tradingMode.writesEnabled()) {
            throw new IllegalStateException("交易模式为DISABLED（实盘交易已禁用）；未向交易所发送请求");
        }
    }

    private static String currentUsername() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    /** Margin and quantity were reserved at this exact leverage. A lower tier needs a new risk decision. */
    private void setLeverage(PendingOrder order, OkxInstrumentRules rules, OkxPositionMode positionMode) {
        int requested = order.leverage();
        if (requested <= 0 || rules.clampLeverage(requested) != requested)
            throw new IllegalStateException("ENTRY_LEVERAGE_REQUIRES_REPLAN");
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instId", order.instId());
        payload.put("lever", String.valueOf(requested));
        payload.put("mgnMode", order.tdMode());
        if ("isolated".equals(order.tdMode()) && positionMode == OkxPositionMode.LONG_SHORT)
            payload.put("posSide", order.posSide());
        var ack = okxOrderGateway.setEntryLeverage(payload,
                hasText(order.clientOrderId()) ? order.clientOrderId() : clientOrderId(order.id(), "e"));
        var rows = ack == null ? null : ack.path("data");
        if (rows == null || !"0".equals(ack.path("code").asText()) || !rows.isArray() || rows.size() != 1)
            throw new IllegalStateException("ENTRY_LEVERAGE_UNCONFIRMED");
        var row = rows.get(0);
        String side = row.path("posSide").asText("");
        String itemCode = row.path("sCode").asText("");
        boolean sameSide = payload.containsKey("posSide") ? payload.get("posSide").equals(side)
                : side.isBlank() || "net".equals(side);
        if (!order.instId().equals(row.path("instId").asText()) || !order.tdMode().equals(row.path("mgnMode").asText())
                || !sameSide || !itemCode.isBlank() && !"0".equals(itemCode)
                || !row.path("lever").asText("").matches(requested + "([.]0+)?")) {
            throw new IllegalStateException("ENTRY_LEVERAGE_UNCONFIRMED");
        }
    }

    static Map<String, Object> orderPayload(PendingOrder order, OkxInstrumentRules rules, OkxPositionMode positionMode) {
        BigDecimal rawContractSize = rules.contractSizeFromBaseQuantity(order.size(), order.price());
        CanonicalExecutablePlan canonicalPlan = order.canonicalExecutablePlan();
        BigDecimal contractSize = canonicalPlan != null
                && canonicalPlan.status() == CanonicalExecutablePlan.CompilationStatus.ACCEPTED
                ? canonicalPlan.entry().executableContractQuantity()
                : order.executableContractQuantity() == null
                ? rules.normalizeEntrySize(order.size(), order.price()) : order.executableContractQuantity();
        if (contractSize.signum() <= 0) {
            if (rawContractSize.signum() > 0 && rawContractSize.compareTo(rules.minSize()) < 0) {
                throw new IllegalStateException("下单数量低于OKX最小下单量，禁止自动放大：raw="
                        + value(rawContractSize) + ", minSz=" + value(rules.minSize()));
            }
            throw new IllegalStateException("OKX下单数量无效，无法按合约步进规整");
        }
        if (rawContractSize.compareTo(contractSize) != 0) {
            log.warn("OKX order size normalized instId={} baseSize={} rawContracts={} finalContracts={} lotSz={} minSz={}",
                    order.instId(), value(order.size()), value(rawContractSize), value(contractSize),
                    value(rules.lotSize()), value(rules.minSize()));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instId", order.instId());
        payload.put("tdMode", order.tdMode());
        payload.put("side", order.side());
        if (positionMode == OkxPositionMode.LONG_SHORT) {
            payload.put("posSide", order.posSide());
        }
        payload.put("ordType", order.orderType().toLowerCase());
        payload.put("sz", value(contractSize));
        payload.put("clOrdId", hasText(order.clientOrderId()) ? order.clientOrderId() : clientOrderId(order.id(), "e"));
        if (!"market".equalsIgnoreCase(order.orderType())) {
            BigDecimal normalizedEntry = canonicalPlan != null
                    && canonicalPlan.status() == CanonicalExecutablePlan.CompilationStatus.ACCEPTED
                    ? canonicalPlan.entry().normalizedEntryPrice() : rules.normalizePrice(order.price());
            payload.put("px", value(normalizedEntry));
        }
        payload.put("attachAlgoOrds", List.of(attachedStopLoss(order, rules)));
        return payload;
    }

    private static Map<String, String> attachedStopLoss(PendingOrder order, OkxInstrumentRules rules) {
        BigDecimal entry = order.price() == null ? BigDecimal.ZERO : order.price();
        BigDecimal stopLoss = order.stopLossPrice() == null ? BigDecimal.ZERO : order.stopLossPrice();
        if (entry.signum() <= 0 || stopLoss.signum() <= 0) {
            throw new IllegalStateException("止损强制要求：计划入场价或止损价无效，禁止交易");
        }
        boolean shortSide = "short".equalsIgnoreCase(order.posSide());
        if ((!shortSide && stopLoss.compareTo(entry) >= 0) || (shortSide && stopLoss.compareTo(entry) <= 0)) {
            throw new IllegalStateException("止损强制要求：计划止损价方向错误，禁止交易");
        }
        CanonicalExecutablePlan canonicalPlan = order.canonicalExecutablePlan();
        BigDecimal normalized = canonicalPlan != null
                && canonicalPlan.status() == CanonicalExecutablePlan.CompilationStatus.ACCEPTED
                ? canonicalPlan.stopLoss().normalizedPrice() : rules.normalizePrice(stopLoss);
        if (normalized.signum() <= 0) {
            throw new IllegalStateException("止损强制要求：止损价无效，禁止交易");
        }
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("attachAlgoClOrdId", attachedStopLossClientOrderId(order));
        payload.put("slTriggerPx", value(normalized));
        payload.put("slOrdPx", "-1");
        return payload;
    }

    public static String attachedStopLossClientOrderId(PendingOrder order) {
        return clientOrderId(order.id(), "sl");
    }

    static Map<String, String> closePositionPayload(String instId, String posSide, String marginMode,
                                                    OkxPositionMode positionMode) {
        return closePositionPayload(instId, posSide, marginMode, positionMode, null);
    }

    static Map<String, String> closePositionPayload(String instId, String posSide, String marginMode,
                                                    OkxPositionMode positionMode, String clOrdId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instId", instId);
        payload.put("mgnMode", hasText(marginMode) ? marginMode : "cross");
        payload.put("autoCxl", "true");
        if (hasText(clOrdId)) {
            payload.put("clOrdId", clOrdId);
        }
        if (positionMode == OkxPositionMode.LONG_SHORT && hasText(posSide) && !"net".equalsIgnoreCase(posSide)) {
            payload.put("posSide", posSide);
        }
        return payload;
    }

    private static String closeSide(PendingOrder order) {
        return "buy".equalsIgnoreCase(order.side()) ? "sell" : "buy";
    }

    private void recordAccepted(PendingOrder order, OrderRecordPayload payload) {
        try {
            recordSubmitted(order, payload);
        } catch (RuntimeException ex) {
            // Exchange acceptance survives failures in local recording/auditing.
            log.error("OKX_ACK_LOCAL_RECORD_FAILED pendingOrderId={} ordId={} clOrdId={}",
                    order.id(), payload.okxOrdId(), payload.clOrdId(), ex);
        }
    }

    private void recordSubmitted(PendingOrder order, OrderRecordPayload payload) {
        if (tradeOrderRecordService != null) {
            tradeOrderRecordService.recordSubmitted(order, payload);
        }
    }

    private void recordFailed(PendingOrder order, OrderRecordPayload payload, String message) {
        if (tradeOrderRecordService != null) {
            tradeOrderRecordService.recordFailed(order, payload, message);
        }
    }

    private static OrderRecordPayload entryRecord(PendingOrder order, Map<String, Object> payload, String okxOrdId) {
        return new OrderRecordPayload(
                "ENTRY",
                text(payload.get("side")),
                text(payload.getOrDefault("posSide", "net")),
                text(payload.get("ordType")),
                new BigDecimal(text(payload.get("sz"))),
                payload.containsKey("px") ? new BigDecimal(text(payload.get("px"))) : order.price(),
                false,
                text(payload.get("clOrdId")),
                okxOrdId
        );
    }

    private static String clientOrderId(UUID orderId, String suffix) {
        String compact = orderId.toString().replace("-", "");
        String cleanSuffix = suffix == null ? "" : suffix.replaceAll("[^A-Za-z0-9]", "");
        int suffixLength = cleanSuffix.length();
        int prefixLength = Math.max(1, Math.min(30 - suffixLength, compact.length()));
        return "qa" + compact.substring(0, prefixLength) + cleanSuffix;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String compact(String message) {
        if (!hasText(message)) {
            return "unknown";
        }
        String value = message.replaceAll("\\s+", " ").trim();
        return value.length() > 240 ? value.substring(0, 240) : value;
    }

    private static String value(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

}

package com.example.quant.okxtrade;

import com.example.quant.agent.platform.PreTradeRiskEngine;
import com.example.quant.config.TradingProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class OkxRestOrderGateway implements OkxOrderGateway {
    private static final Logger log = LoggerFactory.getLogger(OkxRestOrderGateway.class);

    private final OkxRestClient okxRestClient;
    private final TradingMode tradingMode;
    private TradingReadinessService tradingReadinessService;
    private ExposureReductionGuard exposureReductionGuard;
    private PreTradeRiskEngine entryRisk;

    @Autowired
    void configureEntryRisk(PreTradeRiskEngine entryRisk) {
        this.entryRisk = entryRisk;
    }

    public OkxRestOrderGateway(OkxRestClient okxRestClient) {
        this(okxRestClient, null);
    }

    @Autowired
    public OkxRestOrderGateway(OkxRestClient okxRestClient, TradingProperties tradingProperties) {
        this.okxRestClient = okxRestClient;
        this.tradingMode = tradingProperties == null ? TradingMode.DISABLED : tradingProperties.mode();
    }

    @Autowired(required = false)
    void configureTradingReadiness(TradingReadinessService tradingReadinessService) {
        this.tradingReadinessService = tradingReadinessService;
    }

    @Autowired(required = false)
    void configureExposureReductionGuard(ExposureReductionGuard exposureReductionGuard) {
        this.exposureReductionGuard = exposureReductionGuard;
    }

    @Override
    public boolean hasCredentials() {
        return okxRestClient.hasCredentials();
    }

    @Override
    public JsonNode setLeverage(Map<String, String> payload) {
        requireTradingEnabled(context(TradingOperationType.SET_LEVERAGE), payload);
        log.info("POST OKX /api/v5/account/set-leverage instId={} mgnMode={} posSide={} lever={}",
                payload.get("instId"), payload.get("mgnMode"), payload.getOrDefault("posSide", ""), payload.get("lever"));
        return okxRestClient.privatePost("/api/v5/account/set-leverage", payload);
    }

    @Override
    public JsonNode placeOrder(Map<String, Object> payload) {
        return placeOrder(payload, context(isReduceOnly(payload)
                ? TradingOperationType.REDUCE_POSITION : TradingOperationType.OPEN_POSITION));
    }

    @Override
    public JsonNode placeOrder(Map<String, Object> payload, TradingOperationContext context) {
        try {
            var type = context == null ? TradingOperationType.OPEN_POSITION : context.operationType();
            if (type != TradingOperationType.REDUCE_POSITION && type != TradingOperationType.OPEN_POSITION
                    && type != TradingOperationType.ADD_POSITION)
                throw new IllegalStateException("ORDER_OPERATION_MISMATCH");
            requireTradingEnabled(context, stringPayload(payload), payload);
        } catch (RuntimeException ex) {
            throw new OrderNotSubmittedException("PRE_ORDER_SETUP_FAILED: " + ex.getMessage(), ex);
        }
        log.info("POST OKX /api/v5/trade/order instId={} side={} posSide={} ordType={} sz={} clOrdId={}",
                payload.get("instId"), payload.get("side"), payload.get("posSide"), payload.get("ordType"),
                payload.get("sz"), payload.getOrDefault("clOrdId", ""));
        var wire = new java.util.LinkedHashMap<>(payload);
        if ("long".equals(wire.get("posSide")) || "short".equals(wire.get("posSide"))) wire.remove("reduceOnly");
        return okxRestClient.privatePost("/api/v5/trade/order", wire);
    }

    @Override
    public JsonNode queryOrder(Map<String, String> payload) {
        String instId = payload.getOrDefault("instId", "");
        String ordId = payload.getOrDefault("ordId", "");
        String clOrdId = payload.getOrDefault("clOrdId", "");
        log.info("GET OKX /api/v5/trade/order instId={} ordId={} clOrdId={}", instId, ordId, clOrdId);
        String path = "/api/v5/trade/order?instId=" + OkxRestClient.encode(instId);
        if (!ordId.isBlank()) {
            path += "&ordId=" + OkxRestClient.encode(ordId);
        } else if (!clOrdId.isBlank()) {
            path += "&clOrdId=" + OkxRestClient.encode(clOrdId);
        }
        return okxRestClient.privateGet(path);
    }

    @Override
    public JsonNode queryOrderHistory(Map<String, String> payload) {
        String instType = payload.getOrDefault("instType", "SWAP");
        String instId = payload.getOrDefault("instId", "");
        String ordId = payload.getOrDefault("ordId", "");
        String clOrdId = payload.getOrDefault("clOrdId", "");
        String path = "/api/v5/trade/orders-history-archive?instType="
                + OkxRestClient.encode(instType);
        if (!instId.isBlank()) path += "&instId=" + OkxRestClient.encode(instId);
        if (!ordId.isBlank()) path += "&ordId=" + OkxRestClient.encode(ordId);
        else if (!clOrdId.isBlank()) path += "&clOrdId=" + OkxRestClient.encode(clOrdId);
        log.info("GET OKX /api/v5/trade/orders-history-archive instId={} ordId={} clOrdId={}",
                instId, ordId, clOrdId);
        return okxRestClient.privateGet(path);
    }

    @Override
    public JsonNode currentOrders(Map<String, String> payload) {
        String instType = payload.getOrDefault("instType", "SWAP");
        log.info("GET OKX /api/v5/trade/orders-pending instType={}", instType);
        return okxRestClient.privateGet("/api/v5/trade/orders-pending?instType=" + OkxRestClient.encode(instType)
                + (payload.containsKey("instId") ? "&instId=" + OkxRestClient.encode(payload.get("instId")) : "")
                + (payload.containsKey("after") ? "&after=" + OkxRestClient.encode(payload.get("after")) : "")
                + (payload.containsKey("limit") ? "&limit=" + OkxRestClient.encode(payload.get("limit")) : ""));
    }

    @Override
    public JsonNode fills(Map<String, String> payload) {
        String instType = payload.getOrDefault("instType", "SWAP");
        String instId = payload.getOrDefault("instId", "");
        String ordId = payload.getOrDefault("ordId", "");
        String query = "?instType=" + OkxRestClient.encode(instType);
        if (!instId.isBlank()) {
            query += "&instId=" + OkxRestClient.encode(instId);
        }
        if (!ordId.isBlank()) {
            query += "&ordId=" + OkxRestClient.encode(ordId);
        }
        String path = "/api/v5/trade/fills" + query;
        JsonNode response = okxRestClient.privateGet(path);
        if (response == null || !response.path("data").isArray() || response.path("data").isEmpty()) {
            path = "/api/v5/trade/fills-history" + query;
            response = okxRestClient.privateGet(path);
        }
        return collectOrderFillPages(ordId, path, response, okxRestClient::privateGet);
    }

    public TradingMode tradingMode() { return tradingMode; }

    /** All executions of an exact ordinary order, including orders spanning the three-day recent window. */
    public JsonNode executionFillsForBoundAccount(String instrument, String orderId) {
        if (instrument == null || instrument.isBlank() || orderId == null || orderId.isBlank())
            throw new IllegalArgumentException("Instrument and order ID are required");
        String path = "/api/v5/trade/fills-history?instType=SWAP&instId=" + OkxRestClient.encode(instrument)
                + "&ordId=" + OkxRestClient.encode(orderId);
        return collectOrderFillPages(orderId, path, okxRestClient.privateGetForBoundAccount(path),
                okxRestClient::privateGetForBoundAccount);
    }

    private JsonNode collectOrderFillPages(String ordId, String path, JsonNode response,
                                            java.util.function.Function<String, JsonNode> fetch) {
        // Account-wide lookups only need the latest page. Reconciliation needs the entire order.
        if (ordId.isBlank() || response == null || response.path("data").size() < 100) return response;
        var combined = ((com.fasterxml.jackson.databind.node.ObjectNode) response).deepCopy();
        var rows = combined.putArray("data");
        var seenBills = new java.util.HashMap<String, JsonNode>();
        var cursors = new java.util.HashSet<String>();
        while (true) {
            JsonNode page = response.path("data");
            if (!page.isArray() || !"0".equals(response.path("code").asText("0"))) {
                throw new IllegalStateException("OKX 成交明细分页查询失败");
            }
            for (JsonNode fill : page) {
                String bill = fill.path("billId").asText("");
                if (bill.isBlank()) throw new IllegalStateException("OKX 成交明细缺少 billId");
                JsonNode existing = seenBills.putIfAbsent(bill, fill);
                if (existing == null) rows.add(fill);
                else if (!existing.equals(fill)) throw new IllegalStateException("OKX 成交明细重复且不一致");
            }
            if (page.size() < 100) return combined;
            String after = page.get(page.size() - 1).path("billId").asText();
            if (!cursors.add(after)) throw new IllegalStateException("OKX 成交明细分页游标重复");
            response = fetch.apply(path + "&after=" + OkxRestClient.encode(after));
            if (response == null) throw new IllegalStateException("OKX 成交明细分页响应缺失");
        }
    }

    @Override
    public JsonNode currentAlgoOrders(Map<String, String> payload) {
        String instType = payload.getOrDefault("instType", "SWAP");
        String ordType = payload.getOrDefault("ordType", "conditional");
        log.info("GET OKX /api/v5/trade/orders-algo-pending instType={} ordType={}", instType, ordType);
        return okxRestClient.privateGet("/api/v5/trade/orders-algo-pending?instType="
                + OkxRestClient.encode(instType)
                + "&ordType="
                + OkxRestClient.encode(ordType)
                + (payload.containsKey("instId") ? "&instId=" + OkxRestClient.encode(payload.get("instId")) : "")
                + (payload.containsKey("limit") ? "&limit=" + OkxRestClient.encode(payload.get("limit")) : "")
                + (payload.containsKey("after") ? "&after=" + OkxRestClient.encode(payload.get("after")) : ""));
    }

    @Override
    public JsonNode queryAlgoOrder(Map<String, String> payload) {
        String algoId = payload.getOrDefault("algoId", "");
        String algoClOrdId = payload.getOrDefault("algoClOrdId", "");
        String path = "/api/v5/trade/order-algo?";
        if (!algoId.isBlank()) {
            path += "algoId=" + OkxRestClient.encode(algoId);
        } else if (!algoClOrdId.isBlank()) {
            path += "algoClOrdId=" + OkxRestClient.encode(algoClOrdId);
        } else {
            throw new IllegalArgumentException("algoId或algoClOrdId不能为空");
        }
        log.info("GET OKX /api/v5/trade/order-algo algoId={} algoClOrdId={}", algoId, algoClOrdId);
        return okxRestClient.privateGet(path);
    }

    @Override
    public JsonNode placeAlgoOrder(Map<String, String> payload) {
        return placeAlgoOrder(payload, context(algoOperation(payload)));
    }

    @Override
    public JsonNode placeAlgoOrder(Map<String, String> payload, TradingOperationContext context) {
        try {
            if (tradingMode.writesEnabled() && (context == null
                    || (context.operationType() != TradingOperationType.PLACE_STOP_LOSS
                    && context.operationType() != TradingOperationType.PLACE_TAKE_PROFIT
                    && context.operationType() != TradingOperationType.REDUCE_POSITION)))
                throw new IllegalStateException("ALGO_ENTRY_NOT_AUTHORIZED");
            requireTradingEnabled(context, payload);
        } catch (RuntimeException ex) {
            throw new OrderNotSubmittedException("PRE_ALGO_SETUP_FAILED: " + ex.getMessage(), ex);
        }
        log.info("POST OKX /api/v5/trade/order-algo instId={} side={} posSide={} ordType={} sz={} clOrdId={}",
                payload.get("instId"), payload.get("side"), payload.get("posSide"), payload.get("ordType"),
                payload.get("sz"), payload.getOrDefault("algoClOrdId", payload.getOrDefault("clOrdId", "")));
        var wire = new java.util.LinkedHashMap<>(payload);
        if ("long".equals(wire.get("posSide")) || "short".equals(wire.get("posSide"))) wire.remove("reduceOnly");
        return okxRestClient.privatePost("/api/v5/trade/order-algo", wire);
    }

    @Override
    public JsonNode cancelOrder(Map<String, String> payload) {
        requireTradingEnabled(context(TradingOperationType.CANCEL_ORDER), payload);
        log.warn("POST OKX /api/v5/trade/cancel-order instId={} ordId={} clOrdId={}",
                payload.get("instId"), payload.getOrDefault("ordId", ""), payload.getOrDefault("clOrdId", ""));
        return okxRestClient.privatePost("/api/v5/trade/cancel-order", payload);
    }

    @Override
    public JsonNode cancelAlgoOrder(Map<String, String> payload) {
        requireTradingEnabled(context(TradingOperationType.CANCEL_PROTECTION), payload);
        log.warn("POST OKX /api/v5/trade/cancel-algos instId={} algoId={} algoClOrdId={}",
                payload.get("instId"), payload.getOrDefault("algoId", ""), payload.getOrDefault("algoClOrdId", ""));
        return okxRestClient.privatePost("/api/v5/trade/cancel-algos", List.of(payload));
    }

    @Override
    public JsonNode amendAlgoOrder(Map<String, String> payload) {
        return amendAlgoOrder(payload, context(TradingOperationType.AMEND_PROTECTION));
    }

    @Override
    public JsonNode amendAlgoOrder(Map<String, String> payload, TradingOperationContext context) {
        requireTradingEnabled(context, payload);
        log.info("POST OKX /api/v5/trade/amend-algos instId={} algoId={} algoClOrdId={} newSlTriggerPx={} reqId={}",
                payload.get("instId"), payload.getOrDefault("algoId", ""),
                payload.getOrDefault("algoClOrdId", ""), payload.getOrDefault("newSlTriggerPx", ""),
                payload.getOrDefault("reqId", ""));
        var wire = new java.util.LinkedHashMap<>(payload);
        wire.remove("posSide");
        wire.remove("tdMode");
        return okxRestClient.privatePost("/api/v5/trade/amend-algos", wire);
    }

    @Override
    public JsonNode closePosition(Map<String, String> payload) {
        return closePosition(payload, context(TradingOperationType.CLOSE_POSITION));
    }

    @Override
    public JsonNode closePosition(Map<String, String> payload, TradingOperationContext context) {
        try {
            requireTradingEnabled(context, payload);
        } catch (RuntimeException ex) {
            throw new OrderNotSubmittedException("PRE_CLOSE_SETUP_FAILED: " + ex.getMessage(), ex);
        }
        log.warn("POST OKX /api/v5/trade/close-position instId={} posSide={} mgnMode={} autoCxl={}",
                payload.get("instId"), payload.getOrDefault("posSide", ""), payload.get("mgnMode"),
                payload.getOrDefault("autoCxl", ""));
        return okxRestClient.privatePost("/api/v5/trade/close-position", payload);
    }

    private void requireTradingEnabled(TradingOperationContext context, Map<String, String> payload) {
        requireTradingEnabled(context, payload, null);
    }

    private void requireTradingEnabled(TradingOperationContext context, Map<String, String> payload,
                                       Map<String, Object> order) {
        if (!tradingMode.writesEnabled()) {
            audit(context, payload, false, "TRADING_MODE_DISABLED");
            throw new IllegalStateException("交易模式为DISABLED（实盘交易已禁用）；OKX写请求未发送");
        }
        if (context != null && context.operationType().reducesExposure()) {
            if (exposureReductionGuard == null) {
                audit(context, payload, false, "REDUCTION_GUARD_UNAVAILABLE");
                throw new IllegalStateException("降风险验证器不可用；OKX写请求未发送");
            }
            exposureReductionGuard.verify(context, payload);
            audit(context, payload, true, "VERIFIED_RISK_REDUCTION");
            return;
        }
        boolean entry = order != null || (context != null && context.operationType() == TradingOperationType.SET_LEVERAGE);
        boolean ready = tradingReadinessService == null ? !entry : tradingReadinessService.ready();
        if (entry && ready) {
            try {
                if (entryRisk == null) throw new IllegalStateException("ENTRY_GUARD_UNAVAILABLE");
                if (order == null) entryRisk.requireEntriesEnabled();
                else entryRisk.verify(order, tradingMode);
                ready = tradingReadinessService.ready();
            } catch (RuntimeException ex) {
                audit(context, payload, false, "ENTRY_RISK_BLOCKED");
                throw ex;
            }
        }
        if (ready) {
            audit(context, payload, true, "READY");
            return;
        }
        audit(context, payload, false, "INCREASE_EXPOSURE_BLOCKED");
        TradingReadinessService.Snapshot readiness = tradingReadinessService == null
                ? null : tradingReadinessService.snapshot();
        String detail = describeReadinessBlock(readiness);
        throw new IllegalStateException("交易引擎尚未完成启动对账；新增风险操作已阻断"
                + (detail.isBlank() ? "" : "（" + detail + "）")
                + "；OKX写请求未发送");
    }

    private static String describeReadinessBlock(TradingReadinessService.Snapshot readiness) {
        if (readiness == null || readiness.reason() == null || readiness.reason().isBlank()) {
            return "";
        }
        String r = readiness.reason();
        if (r.contains("PRIVATE_WS_RECONCILIATION_PENDING")) {
            return "私有行情/账户WebSocket正在连接对账中，请稍候";
        }
        if (r.contains("EXCHANGE_ALGO_OWNERSHIP_UNKNOWN")) {
            return "交易所存在未识别归属的委托单 (" + r + ")";
        }
        if (r.contains("EXCHANGE_ORPHAN_POSITION") || r.contains("UNMANAGED_POSITIONS")) {
            return "交易所存在未托管持仓 (" + r + ")";
        }
        if (r.contains("TRADING_OWNER_MISSING")) {
            return "尚未绑定OKX交易账户";
        }
        if (r.contains("EXCHANGE_RECONCILIATION_FAILED")) {
            return "OKX交易所对账失败，请检查API权限或网络";
        }
        return r;
    }

    private void audit(TradingOperationContext context, Map<String, String> payload,
                       boolean requestSent, String decisionReason) {
        TradingReadinessService.Snapshot readiness = tradingReadinessService == null
                ? null : tradingReadinessService.snapshot();
        log.info("trading_write_decision pendingOrderId={} tradePlanId={} instId={} owner={} tradingMode={} "
                        + "operationType={} readinessState={} readinessReason={} decisionReason={} requestSent={}",
                context == null ? null : context.pendingOrderId(),
                context == null ? null : context.tradePlanId(),
                payload == null ? null : payload.get("instId"),
                context == null ? null : context.owner(),
                tradingMode,
                context == null ? TradingOperationType.OPEN_POSITION : context.operationType(),
                readiness == null ? "NOT_CONFIGURED" : readiness.state(),
                readiness == null ? "NOT_CONFIGURED" : readiness.reason(),
                decisionReason,
                requestSent);
    }

    private static TradingOperationContext context(TradingOperationType operationType) {
        return TradingOperationContext.of(operationType, null, null, null);
    }

    private static TradingOperationType algoOperation(Map<String, String> payload) {
        if (hasText(payload == null ? null : payload.get("slTriggerPx"))) {
            return TradingOperationType.PLACE_STOP_LOSS;
        }
        if (hasText(payload == null ? null : payload.get("tpTriggerPx"))) {
            return TradingOperationType.PLACE_TAKE_PROFIT;
        }
        return "true".equalsIgnoreCase(payload == null ? null : payload.get("reduceOnly"))
                ? TradingOperationType.REDUCE_POSITION : TradingOperationType.OPEN_POSITION;
    }

    private static boolean isReduceOnly(Map<String, Object> payload) {
        Object value = payload == null ? null : payload.get("reduceOnly");
        return value instanceof Boolean bool ? bool : "true".equalsIgnoreCase(String.valueOf(value));
    }

    private static Map<String, String> stringPayload(Map<String, Object> payload) {
        java.util.LinkedHashMap<String, String> converted = new java.util.LinkedHashMap<>();
        if (payload != null) {
            payload.forEach((key, value) -> converted.put(key, value == null ? "" : String.valueOf(value)));
        }
        return converted;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}

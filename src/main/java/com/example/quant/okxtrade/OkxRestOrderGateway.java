package com.example.quant.okxtrade;

import com.example.quant.agent.platform.PreTradeRiskEngine;
import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.auth.AuthUserContext;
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
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.quant.latency.ExecutionPulse pulse;
    private static final Logger log = LoggerFactory.getLogger(OkxRestOrderGateway.class);

    private final OkxRestClient okxRestClient;
    private final TradingMode tradingMode;
    private TradingReadinessService tradingReadinessService;
    private ExposureReductionGuard exposureReductionGuard;
    private PreTradeRiskEngine entryRisk;
    private DecisionJournal journal;
    @Autowired
    private com.example.quant.agent.platform.SingleSymbolAccountLock accountLock;

    @Autowired
    void configureJournal(DecisionJournal journal) {
        this.journal = journal;
    }

    @Override
    public void prepareEntry(String id, String symbol, String direction, Long agent, Map<String, ?> facts) {
        if (journal == null || !tradingMode.writesEnabled()) throw new IllegalStateException("JOURNAL_UNAVAILABLE");
        journal.prepare(id, symbol, direction, agent, org.slf4j.MDC.get("coverageScanId"), facts);
    }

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
        return setEntryLeverage(payload, null);
    }

    @Override
    public JsonNode setEntryLeverage(Map<String, String> payload, String id) {
        String symbol = payload == null ? null : payload.get("instId");
        String owner = AuthUserContext.currentUsername().orElse(null);
        long observed = pulse == null ? 0L : pulse.accountVersion(owner);
        long marketVersion = pulse == null ? 0L : pulse.marketVersion(symbol);
        requireTradingEnabled(context(TradingOperationType.SET_LEVERAGE), payload);
        if (journal == null || id == null) throw new IllegalStateException("JOURNAL_INTENT_MISSING");
        var reject = journal.leverage(id, payload);
        try {
            entryRisk.requireEntriesEnabled();
            if (!tradingReadinessService.ready()) throw new IllegalStateException("ENTRY_NOT_READY");
            log.info("POST OKX /api/v5/account/set-leverage instId={} mgnMode={} posSide={} lever={}",
                    symbol, payload.get("mgnMode"), payload.getOrDefault("posSide", ""), payload.get("lever"));
            return okxRestClient.privatePost("/api/v5/account/set-leverage", payload,
                    (OkxRestClient.FinalEntryCheck) () -> {
                        verifyEntryBeforeSend(null, null);
                        EntryObservation.requireCurrent(symbol);
                        requireCurrentEpoch(symbol, marketVersion, owner, observed);
                    });
        } catch (RuntimeException failure) {
            // This rejects the entry attempt. The leverage operation itself may still be uncertain.
            if (reject != null) reject.accept(safeReason(failure));
            throw failure;
        }
    }

    private void requireCurrentEpoch(String symbol, long marketVersion, String owner, long observed) {
        if (pulse != null && (!pulse.trusted(symbol) || pulse.marketVersion(symbol) != marketVersion))
            throw new OrderNotSubmittedException("MARKET_UNTRUSTED", null);
        if (pulse != null && pulse.accountVersion(owner) != observed)
            throw new OrderNotSubmittedException("ENTRY_ACCOUNT_CHANGED", null);
    }

    @Override
    public JsonNode placeOrder(Map<String, Object> payload) {
        return placeOrder(payload, context(isReduceOnly(payload)
                ? TradingOperationType.REDUCE_POSITION : TradingOperationType.OPEN_POSITION));
    }

    @Override
    public JsonNode placeOrder(Map<String, Object> payload, TradingOperationContext context) {
        try (var priority = com.example.quant.crypto.OkxRequestPriority.protection(
                context != null && context.operationType().reducesExposure())) {
            return sendOrder(payload,context);
        }
    }

    private JsonNode sendOrder(Map<String,Object> payload,TradingOperationContext context) {
        var type = context == null ? TradingOperationType.OPEN_POSITION : context.operationType();
        String symbol = payload == null ? null : (String)payload.get("instId");
        String owner = AuthUserContext.currentUsername().orElse(null);
        long observed = pulse == null ? 0L : pulse.accountVersion(owner);
        long marketVersion = pulse == null ? 0L : pulse.marketVersion(symbol);
        if (!type.reducesExposure()) com.example.quant.latency.ExecutionSpan.decided();
        var gate = new SendGate();
        Runnable recheck;
        try {
            if (type != TradingOperationType.REDUCE_POSITION && type != TradingOperationType.OPEN_POSITION
                    && type != TradingOperationType.ADD_POSITION)
                throw new IllegalStateException("ORDER_OPERATION_MISMATCH");
            if (!type.reducesExposure() && pulse != null && symbol != null && !pulse.trusted(symbol))
                throw new IllegalStateException("MARKET_UNTRUSTED");
            if (!type.reducesExposure()) EntryObservation.requireCurrent(symbol);
            recheck = requireTradingEnabled(context, stringPayload(payload), payload,gate);
        } catch (RuntimeException ex) {
            if (!type.reducesExposure() && !gate.notSent(ex)) observation(payload, "REJECTED", safeReason(ex), null);
            throw new OrderNotSubmittedException("PRE_ORDER_SETUP_FAILED: " + ex.getMessage(), ex);
        }
        log.info("POST OKX /api/v5/trade/order instId={} side={} posSide={} ordType={} sz={} clOrdId={}",
                payload.get("instId"), payload.get("side"), payload.get("posSide"), payload.get("ordType"),
                payload.get("sz"), payload.getOrDefault("clOrdId", ""));
        var wire = new java.util.LinkedHashMap<>(payload);
        if ("long".equals(wire.get("posSide")) || "short".equals(wire.get("posSide"))) wire.remove("reduceOnly");
        long sent = System.nanoTime();
        JsonNode response;
        try {
            if (context != null) context.requireCurrent();
            if (!type.reducesExposure()) {
                com.example.quant.latency.ExecutionSpan.submissionStart();
                response = okxRestClient.privatePost("/api/v5/trade/order", wire,
                        (OkxRestClient.FinalEntryCheck) () -> {
                            verifyEntryBeforeSend(context, recheck);
                            EntryObservation.requireCurrent(symbol);
                            // Any private account change during the complete risk round invalidates
                            // that approval. Re-evaluate from scratch, never chase an expired quote.
                            requireCurrentEpoch(symbol, marketVersion, owner, observed);
                            gate.permit.sending();
                        });
            } else if (context != null && context.submissionCheck() != null) {
                response = okxRestClient.privatePost("/api/v5/trade/order", wire, context::requireCurrent);
            } else {
                response = okxRestClient.privatePost("/api/v5/trade/order", wire);
            }
        } catch (RuntimeException ex) {
            if (!type.reducesExposure()) {
                boolean blocked = ex instanceof OrderNotSubmittedException;
                if (!blocked || !gate.notSent(ex)) observation(payload, blocked ? "REJECTED" : ex instanceof OkxApiRejectedException
                        ? "EXCHANGE_REJECTED" : "UNKNOWN", safeReason(ex), null);
            }
            throw ex;
        }
        if (!type.reducesExposure()) {
            var row = response == null ? null : response.path("data").path(0);
            observation(payload, receiptStage(response, payload),
                    null, DecisionJournal.fields("exchangeCode", response == null ? null : response.path("code").asText(null),
                            "orderCode", row == null ? null : row.path("sCode").asText(null), "exchangeOrderId", row == null ? null : row.path("ordId").asText(null),
                            "latencyMs", (System.nanoTime() - sent) / 1_000_000L));
        }
        return response;
    }

    static String receiptStage(JsonNode response) {
        return receiptStage(response, null);
    }

    static String receiptStage(JsonNode response, Map<String, ?> payload) {
        try {
            OrderEvidence.acknowledged(response, payload);
            return "ACK";
        } catch (OkxApiRejectedException rejected) {
            return "EXCHANGE_REJECTED";
        } catch (IllegalStateException uncertain) {
            return "UNKNOWN";
        }
    }

    private static String safeReason(RuntimeException ex) {
        for (Throwable cause=ex; cause!=null; cause=cause.getCause()) {
            String message=cause.getMessage();
            if (message!=null && message.matches("[A-Z_0-9]{1,100}")) return message;
            int delimiter = message == null ? -1 : message.indexOf(':');
            if (delimiter > 0 && delimiter <= 100) {
                String code = message.substring(0, delimiter);
                if (code.matches("(ENTRY|MARKET|AGENT|ACCOUNT|JOURNAL|RISK)_[A-Z_0-9]+")) return code;
            }
            if (cause.getCause()==cause) break;
        }
        return ex.getClass().getSimpleName();
    }

    private void observation(Map<String, Object> payload, String stage, String reason, Map<String, ?> facts) {
        com.example.quant.latency.ExecutionSpan.finish(stage, reason);
        if (journal == null || payload == null) return;
        var trace = com.example.quant.agent.journal.DecisionTrace.current();
        journal.observe(AuthUserContext.currentUsername().orElse(null), java.util.Objects.toString(payload.get("clOrdId"), null),
                trace == null ? org.slf4j.MDC.get("coverageScanId") : trace.scan(), trace == null ? null : trace.agent(), String.valueOf(payload.get("instId")),
                "buy".equals(payload.get("side")) ? "LONG" : "SHORT", stage, reason, null,
                facts == null ? Map.of() : facts);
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
        // Archive supports instrument/time bounds. Match ordId and clOrdId on the returned page.
        String begin = payload.get("begin");
        if (begin != null && begin.matches("[0-9]{1,17}")) path += "&begin=" + begin;
        String after = payload.get("after");
        if (after != null && after.matches("[0-9]{1,32}")) path += "&after=" + after;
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
        if (context != null && context.submissionCheck() != null) {
            context.requireCurrent();
            return okxRestClient.privatePost("/api/v5/trade/close-position", payload, context::requireCurrent);
        }
        return okxRestClient.privatePost("/api/v5/trade/close-position", payload);
    }

    private void requireTradingEnabled(TradingOperationContext context, Map<String, String> payload) {
        requireTradingEnabled(context, payload, null,null);
    }

    private void verifyEntryBeforeSend(TradingOperationContext context, Runnable recheck) {
        try {
            // Check inside every transport attempt, including after a rate-limiter wait. Exits do not use this gate.
            if (accountLock != null) accountLock.requireEntryLease(AuthUserContext.currentUsername()
                    .orElse(com.example.quant.account.OkxCredentialStore.SYSTEM_USER));
            entryRisk.requireEntriesEnabled();
            if (!tradingReadinessService.ready()) throw new IllegalStateException("ENTRY_NOT_READY");
            if (recheck != null) recheck.run();
            if (context != null) context.requireCurrent();
        } catch (OrderNotSubmittedException blocked) {
            throw blocked;
        } catch (RuntimeException blocked) {
            throw new OrderNotSubmittedException("PRE_SUBMISSION_GUARD_FAILED: " + safeReason(blocked), blocked);
        }
    }

    private static final class SendGate {
        private DecisionJournal.Submission permit;
        private boolean notSent(RuntimeException blocked) {
            if (permit == null) return false;
            try {
                String reason = safeReason(blocked);
                if (!permit.abandon(reason)) return false;
                com.example.quant.latency.ExecutionSpan.finish("REJECTED",reason);
                return true;
            }
            catch (RuntimeException failure) {
                // An uncertain withdrawal keeps the unique key. Never convert a blocked write to a retry.
                blocked.addSuppressed(failure);
                log.error("ENTRY_APPROVAL_WITHDRAWAL_FAILED cause={}",failure.getClass().getSimpleName());
                return false;
            }
        }
    }

    private Runnable requireTradingEnabled(TradingOperationContext context, Map<String, String> payload,
                                           Map<String, Object> order, SendGate gate) {
        Runnable recheck = null;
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
            return null;
        }
        boolean entry = order != null || (context != null && context.operationType() == TradingOperationType.SET_LEVERAGE);
        boolean ready = tradingReadinessService == null ? !entry : tradingReadinessService.ready();
        if (entry && ready) {
            try {
                if (entryRisk == null) throw new IllegalStateException("ENTRY_GUARD_UNAVAILABLE");
                if (order == null) entryRisk.requireEntriesEnabled();
                else {
                    com.example.quant.latency.ExecutionSpan.riskStart();
                    PreTradeRiskEngine.Approval approval;
                    try { approval = entryRisk.verify(order, tradingMode); }
                    finally { com.example.quant.latency.ExecutionSpan.riskEnd(); }
                    if (journal == null || approval == null) throw new IllegalStateException("JOURNAL_UNAVAILABLE");
                    gate.permit = journal.authorize(order, approval.facts());
                    if (gate.permit == null) throw new IllegalStateException("JOURNAL_APPROVAL_MISSING");
                    com.example.quant.latency.ExecutionSpan.approved();
                    // A journal write can consume the remaining quote lifetime.
                    entryRisk.requireEntriesEnabled();
                    recheck = approval.recheck();
                    recheck.run();
                }
                ready = tradingReadinessService.ready();
            } catch (RuntimeException ex) {
                audit(context, payload, false, "ENTRY_RISK_BLOCKED");
                throw ex;
            }
        }
        if (ready) {
            audit(context, payload, true, "READY");
            return recheck;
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

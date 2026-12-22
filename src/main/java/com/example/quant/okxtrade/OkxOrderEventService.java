package com.example.quant.okxtrade;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.ledger.TradeFillLedgerService;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OkxOrderEventService {
    private String exchangeMode = "UNKNOWN";

    @org.springframework.beans.factory.annotation.Autowired
    void configureExchangeMode(com.example.quant.config.TradingProperties properties) {
        exchangeMode = properties.mode().name();
    }

    private final TradeOrderRepository repository;
    private final TradeFillLedgerService fillLedger;

    public OkxOrderEventService(TradeOrderRepository repository, TradeFillLedgerService fillLedger) {
        this.repository = repository;
        this.fillLedger = fillLedger;
    }

    @Transactional
    public boolean apply(JsonNode event) {
        if (event == null || !text(event, "instType").isBlank() && !"SWAP".equals(text(event, "instType"))) {
            return false;
        }
        Optional<TradeOrderEntity> existing = find(event);
        if (existing.isEmpty()) {
            return false;
        }
        TradeOrderEntity order = existing.get();
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        if (!owner.equals(order.getUserName()) || !exchangeMode.equals(order.getExchangeMode())
                || conflict(order.getInstId(), text(event, "instId"))
                || conflict(order.getOkxOrdId(), text(event, "ordId"))
                || conflict(order.getClOrdId(), text(event, "clOrdId"))
                || conflict(order.getSide(), text(event, "side"))
                || conflict(order.getPosSide(), text(event, "posSide"))) return false;
        Instant eventTime = time(text(event, "uTime"));
        if (eventTime == null) {
            return false;
        }
        BigDecimal filled = number(event, "accFillSz");
        if (filled == null || filled.signum() < 0) return false;
        String state = text(event, "state");
        String exchangeStatus = OkxCurrentOrderSyncService.localStatus(state, filled);
        if (OkxCurrentOrderSyncService.isTerminalStatus(order.getStatus())
                || !OkxCurrentOrderSyncService.canMergeFacts(order, exchangeStatus, filled, eventTime)
                || (eventTime.equals(order.getOkxUpdatedAt()) && state.equals(order.getOkxState())
                && filled.compareTo(nonNull(order.getFilledSize())) == 0)) {
            return false;
        }
        BigDecimal requested = number(event, "sz");
        if (requested == null || requested.signum() <= 0 || requested.compareTo(filled) < 0) return false;
        BigDecimal lastFillSize = decimal(event, "fillSz");
        boolean terminalFillsIncomplete = "FILLED".equals(exchangeStatus)
                && lastFillSize.compareTo(filled) < 0;
        var fill = lastFill(event);
        BigDecimal delta = filled.subtract(nonNull(order.getFilledSize()));
        boolean unverified = delta.signum() > 0 && (!fill.complete() || delta.compareTo(lastFillSize) != 0);
        if (terminalFillsIncomplete || unverified) order.setFillFactsPending(true);
        // Preserve the monotonic exchange order state. A separate durable marker tracks missing
        // economic facts even on a terminal order, independently of whether detail polling resumes.
        String nextStatus = terminalFillsIncomplete ? "RECONCILING" : exchangeStatus;
        if (order.getOkxOrdId() == null && !text(event,"ordId").isBlank()) order.setOkxOrdId(text(event,"ordId"));
        order.setSize(requested);
        order.setFilledSize(filled);
        order.setRemainingSize(OkxCurrentOrderSyncService.remaining(requested, filled));
        order.setAverageFillPrice(decimal(event, "avgPx"));
        order.setOkxUpdatedAt(eventTime);
        order.setOkxState(state);
        order.setStatus(nextStatus);
        order.setErrorMessage(terminalFillsIncomplete ? "TERMINAL_FILLS_INCOMPLETE"
                : unverified ? "FILL_FACTS_INCOMPLETE"
                : "RECONCILING".equals(nextStatus) ? "UNRECOGNIZED_WS_ORDER_STATE" : null);
        order.setUpdatedAt(Instant.now());
        repository.save(order);
        if (fill.complete() && lastFillSize.compareTo(filled) <= 0) fillLedger.record(order, fill);
        return true;
    }

    private Optional<TradeOrderEntity> find(JsonNode event) {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        String ordId = text(event, "ordId");
        if (!ordId.isBlank()) {
            Optional<TradeOrderEntity> byOrderId = repository.findFirstByUserNameAndOkxOrdIdAndExchangeMode(owner, ordId, exchangeMode);
            if (byOrderId.isPresent()) {
                return byOrderId;
            }
        }
        String clOrdId = text(event, "clOrdId");
        return clOrdId.isBlank() ? Optional.empty() : repository.findFirstByUserNameAndClOrdIdAndExchangeMode(owner, clOrdId, exchangeMode);
    }

    private static boolean conflict(String expected, String actual) {
        return expected != null && !expected.isBlank() && !actual.isBlank() && !actual.equals(expected);
    }

    private static OkxCurrentOrderService.Fill lastFill(JsonNode event) {
        return new OkxCurrentOrderService.Fill(text(event,"tradeId"),text(event,"side"),text(event,"posSide"),
                number(event,"fillPx"),number(event,"fillSz"),number(event,"fillFee"),
                text(event,"fillFeeCcy"), number(event,"fillPnl"),time(text(event,"fillTime")));
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("").trim();
    }

    private static BigDecimal number(JsonNode node, String field) {
        try {
            return new BigDecimal(text(node, field));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        return nonNull(number(node,field));
    }

    private static Instant time(String epochMillis) {
        try {
            return epochMillis.isBlank() ? null : Instant.ofEpochMilli(Long.parseLong(epochMillis));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal nonNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}

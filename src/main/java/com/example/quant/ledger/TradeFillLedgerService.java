package com.example.quant.ledger;

import com.example.quant.account.ClosePositionRecordEntity;
import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.okxtrade.OkxCurrentOrderService;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class TradeFillLedgerService {
    private String exchangeMode = "UNKNOWN";

    @org.springframework.beans.factory.annotation.Autowired
    void configureExchangeMode(com.example.quant.config.TradingProperties properties) {
        exchangeMode = properties.mode().name();
    }

    private final TradeFillRepository repository;

    public TradeFillLedgerService(TradeFillRepository repository) {
        this.repository = repository;
    }

    public void record(TradeOrderEntity order, OkxCurrentOrderService.Fill fill) {
        if (order == null || !exchangeMode.equals(order.getExchangeMode()) || fill == null || !fill.complete()) {
            return;
        }
        if (repository.findByUserNameAndInstIdAndTradeIdAndExchangeMode(
                order.getUserName(), order.getInstId(), fill.tradeId(), exchangeMode).isPresent()) {
            return;
        }
        TradeFillEntity row = new TradeFillEntity();
        row.setExchangeMode(exchangeMode);
        row.setUserName(order.getUserName());
        row.setTradePlanId(order.getTradePlanId());
        row.setPendingOrderId(order.getPendingOrderId());
        row.setInstId(order.getInstId());
        row.setOrdId(order.getOkxOrdId());
        row.setClOrdId(order.getClOrdId());
        row.setTradeId(fill.tradeId());
        row.setSide(fill.side());
        row.setPosSide(fill.posSide());
        row.setFillPrice(fill.fillPrice());
        row.setFillSize(fill.fillSize());
        row.setFee(fill.fee());
        row.setFeeCurrency(fill.feeCurrency());
        row.setFillPnl(fill.fillPnl());
        row.setFillTime(fill.executionTime());
        save(row, order.getOrderRole(), fill.executionTime(),
                order.getProtectionTriggerPrice() == null ? order.getPrice() : order.getProtectionTriggerPrice());
    }

    public void record(ClosePositionRecordEntity close, String ordId, OkxCurrentOrderService.Fill fill) {
        if (close == null || !exchangeMode.equals(close.getExchangeMode()) || fill == null || !fill.complete() || blank(ordId)) {
            return;
        }
        if (repository.findByUserNameAndInstIdAndTradeIdAndExchangeMode(
                close.getUserName(), close.getInstId(), fill.tradeId(), exchangeMode).isPresent()) {
            return;
        }
        TradeFillEntity row = new TradeFillEntity();
        row.setExchangeMode(exchangeMode);
        row.setUserName(close.getUserName());
        row.setPendingOrderId(close.getPendingOrderId());
        row.setInstId(close.getInstId());
        row.setOrdId(ordId);
        row.setClOrdId(close.getCloseClOrdId());
        row.setTradeId(fill.tradeId());
        row.setSide(fill.side());
        row.setPosSide(fill.posSide());
        row.setFillPrice(fill.fillPrice());
        row.setFillSize(fill.fillSize());
        row.setFee(fill.fee());
        row.setFeeCurrency(fill.feeCurrency());
        row.setFillPnl(fill.fillPnl());
        row.setFillTime(fill.executionTime());
        save(row, "CLOSE", fill.executionTime(), null);
    }

    public List<TradeFillEntity> fillsForPendingOrder(String userName, String pendingOrderId) {
        if (blank(userName) || blank(pendingOrderId)) {
            return List.of();
        }
        List<TradeFillEntity> rows = repository.findByUserNameAndPendingOrderId(userName, pendingOrderId);
        return rows == null ? List.of() : rows.stream()
                .filter(row -> userName.equals(row.getUserName()) && exchangeMode.equals(row.getExchangeMode())).toList();
    }

    public boolean noRecordedExecution(TradeOrderEntity order) {
        return !blank(order.getUserName()) && exchangeMode.equals(order.getExchangeMode())
                && !blank(order.getInstId()) && !blank(order.getOkxOrdId())
                && repository.findByUserNameAndExchangeModeAndInstIdAndOrdId(
                    order.getUserName(), exchangeMode, order.getInstId(), order.getOkxOrdId()).isEmpty();
    }

    /** Clear the durable uncertainty marker only after matching every exchange fact to the ledger. */
    @org.springframework.transaction.annotation.Transactional
    public boolean confirmed(TradeOrderEntity order, List<OkxCurrentOrderService.Fill> expected) {
        if (expected == null || expected.isEmpty() || !exchangeMode.equals(order.getExchangeMode())
                || order.getFilledSize() == null || order.getFilledSize().signum() <= 0) return false;
        var rows = repository.findByUserNameAndExchangeModeAndInstIdAndOrdId(
                order.getUserName(),exchangeMode,order.getInstId(),order.getOkxOrdId());
        if (rows.size() != expected.size()) return false;
        var byId = new java.util.HashMap<String,TradeFillEntity>();
        for (var row : rows) {
            if (!order.getUserName().equals(row.getUserName()) || !exchangeMode.equals(row.getExchangeMode())
                    || !order.getInstId().equals(row.getInstId()) || !order.getOkxOrdId().equals(row.getOrdId())
                    || byId.put(row.getTradeId(),row) != null) return false;
        }
        var missingTimes = new java.util.LinkedHashMap<TradeFillEntity, Instant>();
        for (var item : expected) {
            var row = byId.remove(item.tradeId());
            if (row == null || !item.complete() || !item.side().equalsIgnoreCase(row.getSide())
                    || !item.feeCurrency().equalsIgnoreCase(row.getFeeCurrency())
                    || row.getExecutionTime() != null && !item.executionTime().equals(row.getExecutionTime())
                    || !blank(row.getPosSide()) && !row.getPosSide().equalsIgnoreCase(item.posSide())
                    || !blank(order.getSide()) && !order.getSide().equalsIgnoreCase(item.side())
                    || row.getFillPrice() == null || row.getFillPrice().compareTo(item.fillPrice()) != 0
                    || row.getFillSize() == null || row.getFillSize().compareTo(item.fillSize()) != 0
                    || row.getFillPnl() == null || row.getFillPnl().compareTo(item.fillPnl()) != 0
                    || row.getFee() == null || row.getFee().compareTo(item.fee()) != 0) return false;
            if (row.getExecutionTime() == null) missingTimes.put(row,item.executionTime());
        }
        if (!byId.isEmpty() || order.getFilledSize().compareTo(expected.stream().map(OkxCurrentOrderService.Fill::fillSize)
                .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add)) != 0) return false;
        missingTimes.forEach((row, execution) -> {
            if (repository.restoreExecutionTime(row.rowId(),row.getUserName(),exchangeMode,row.getInstId(),
                    row.getOrdId(),row.getTradeId(),execution) != 1)
                throw new IllegalStateException("TRADE_FILL_CHANGED_DURING_RECONCILIATION");
        });
        return true;
    }

    private void save(TradeFillEntity row, String role, Instant executed, java.math.BigDecimal reference) {
        try {
            row.queueJournal(role, reference, executed);
            repository.saveAndFlush(row);
        } catch (DataIntegrityViolationException conflict) {
            if (repository.findByUserNameAndInstIdAndTradeIdAndExchangeMode(
                    row.getUserName(), row.getInstId(), row.getTradeId(), exchangeMode).isEmpty()) throw conflict;
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}

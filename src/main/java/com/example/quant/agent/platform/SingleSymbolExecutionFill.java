package com.example.quant.agent.platform;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;

@Entity
@Table(name = "single_symbol_execution_fill")
public class SingleSymbolExecutionFill {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "trade_record_id") private Long tradeRecordId;
    @Column(name = "level_code") private String level;
    @Column(name = "order_id") private String orderId;
    @Column(name = "exchange_trade_id") private String exchangeTradeId;
    private String side;
    private BigDecimal price;
    private BigDecimal size;
    @Column(name = "signed_fee") private BigDecimal signedFee;
    @Column(name = "fee_currency") private String feeCurrency;
    @Column(name = "executed_at") private Instant executedAt;
    @Column(name = "reference_price") private BigDecimal referencePrice;
    @Column(name = "trigger_price") private BigDecimal triggerPrice;
    @Column(name = "journal_pending", updatable = false) private Boolean journalPending;

    protected SingleSymbolExecutionFill() {}

    SingleSymbolExecutionFill(Long tradeRecordId, String level, String orderId, String exchangeTradeId,
                              String side, BigDecimal price, BigDecimal size, BigDecimal signedFee,
                              String feeCurrency, Instant executedAt, BigDecimal referencePrice, BigDecimal triggerPrice) {
        this.tradeRecordId = tradeRecordId;
        this.level = level;
        this.orderId = orderId;
        this.exchangeTradeId = exchangeTradeId;
        this.side = side;
        this.price = price;
        this.size = size;
        this.signedFee = signedFee;
        this.feeCurrency = feeCurrency;
        this.executedAt = executedAt;
        this.referencePrice = referencePrice;
        this.triggerPrice = triggerPrice;
        this.journalPending = true;
    }

    @JsonIgnore public Long getTradeRecordId() { return tradeRecordId; }
    public String getLevel() { return level; }
    public String getOrderId() { return orderId; }
    public String getExchangeTradeId() { return exchangeTradeId; }
    public String getSide() { return side; }
    public BigDecimal getPrice() { return price; }
    public BigDecimal getSize() { return size; }
    public BigDecimal getSignedFee() { return signedFee; }
    public String getFeeCurrency() { return feeCurrency; }
    public Instant getExecutedAt() { return executedAt; }
    public BigDecimal getReferencePrice() { return referencePrice; }
    public BigDecimal getTriggerPrice() { return triggerPrice; }
    public BigDecimal getAdverseSlippagePct() {
        BigDecimal move = "buy".equals(side) ? price.subtract(referencePrice) : referencePrice.subtract(price);
        return move.divide(referencePrice, MathContext.DECIMAL128).movePointRight(2);
    }

    boolean sameExchangeFacts(SingleSymbolExecutionFill other) {
        return level.equals(other.level) && orderId.equals(other.orderId) && side.equals(other.side)
                && price.compareTo(other.price) == 0 && size.compareTo(other.size) == 0
                && signedFee.compareTo(other.signedFee) == 0 && feeCurrency.equals(other.feeCurrency)
                && executedAt.equals(other.executedAt);
    }
}

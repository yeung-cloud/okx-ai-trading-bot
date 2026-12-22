package com.example.quant.agent.platform;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "single_symbol_trade_record")
public class SingleSymbolTradeRecordEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "agent_id", nullable = false)
    private Long agentId;

    @Column(name = "user_name", nullable = false, length = 128)
    private String userName;

    @Column(name = "symbol", nullable = false, length = 64)
    private String symbol;

    @Column(name = "direction", nullable = false, length = 16)
    private String direction;

    @Column(name = "order_id", length = 64)
    private String orderId;

    @Column(name = "margin_usdt", nullable = false, precision = 18, scale = 4)
    private BigDecimal marginUsdt;

    @Column(name = "leverage", nullable = false)
    private int leverage;

    @Column(name = "contract_size", nullable = false, precision = 20, scale = 8)
    private BigDecimal contractSize;

    @Column(name = "entry_price", nullable = false, precision = 20, scale = 8)
    private BigDecimal entryPrice;

    @Column(name = "tp_price", precision = 20, scale = 8)
    private BigDecimal tpPrice;

    @Column(name = "sl_price", precision = 20, scale = 8)
    private BigDecimal slPrice;

    @Column(name = "exit_price", precision = 20, scale = 8)
    private BigDecimal exitPrice;

    @Column(name = "realized_pnl_usdt", precision = 18, scale = 4)
    private BigDecimal realizedPnlUsdt;

    @Column(name = "fee_usdt", nullable = false, precision = 18, scale = 4)
    private BigDecimal feeUsdt = BigDecimal.ZERO;

    @Column(name = "status", nullable = false, length = 32)
    private String status;

    @Column(name = "ai_direction_mode")
    private String aiDirectionMode;
    @Column(name = "ai_raw_direction")
    private String aiRawDirection;
    @Column(name = "signal_source")
    private String signalSource;

    public String getAiDirectionMode() { return aiDirectionMode; }
    public String getAiRawDirection() { return aiRawDirection; }
    public String getSignalSource() { return signalSource; }
    void setSignal(SingleSymbolAiAdvisor.Signal signal) {
        if (signal == null) return;
        signalSource = signal.source();
        aiRawDirection = signal.rawDirection();
        aiDirectionMode = signal.mode() == null ? null : signal.mode().name();
    }

    @Column(name = "ai_model", length = 64)
    private String aiModel;

    @Column(name = "analysis_reason", length = 512)
    private String analysisReason;

    @Column(name = "opened_at", nullable = false)
    private Instant openedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    @Column(name = "settlement_received_at")
    private Instant settlementReceivedAt;

    @jakarta.persistence.Transient
    private java.util.List<SingleSymbolExitAudit.Execution> exitExecutions = java.util.List.of();
    public java.util.List<SingleSymbolExitAudit.Execution> getExitExecutions() { return exitExecutions; }
    void setExitExecutions(java.util.List<SingleSymbolExitAudit.Execution> value) { exitExecutions = value; }

    @jakarta.persistence.Transient
    private java.util.List<SingleSymbolExecutionFill> executionFills = java.util.List.of();
    @Column(name = "fill_audit_complete", updatable = false)
    private Boolean executionFillAuditComplete;
    public boolean isExecutionFillAuditComplete() { return Boolean.TRUE.equals(executionFillAuditComplete); }
    public java.util.List<SingleSymbolExecutionFill> getExecutionFills() { return executionFills; }
    void setExecutionFills(java.util.List<SingleSymbolExecutionFill> fills) { executionFills = fills; }

    public BigDecimal getEntryAdverseSlippagePct() {
        if (referenceEntryPrice == null || referenceEntryPrice.signum() <= 0 || entryPrice == null) return null;
        BigDecimal move = entryPrice.subtract(referenceEntryPrice).divide(referenceEntryPrice, java.math.MathContext.DECIMAL128);
        return ("SHORT".equals(direction) ? move.negate() : move).movePointRight(2);
    }

    @Column(name = "exchange_mode", length = 16, updatable = false)
    private String exchangeMode;
    public String getExchangeMode() { return exchangeMode; }
    public void setExchangeMode(String value) { exchangeMode = value; }

    @Column(name = "exit_policy_json", columnDefinition = "TEXT")
    private String exitPolicyJson;
    @Column(name = "initial_stop_price", precision = 28, scale = 12)
    private BigDecimal initialStopPrice;
    @Column(name = "reference_entry_price", precision = 28, scale = 12)
    private BigDecimal referenceEntryPrice;
    @Column(name = "initial_notional_usdt", precision = 30, scale = 12)
    private BigDecimal initialNotionalUsdt;
    @Column(name = "tp3_price", precision = 28, scale = 12)
    private BigDecimal tp3Price;
    @Column(name = "confirmed_stop_size", precision = 28, scale = 12)
    private BigDecimal confirmedStopSize;
    @Column(name = "actual_entry_fee_usdt", precision = 30, scale = 12)
    private BigDecimal actualEntryFeeUsdt;
    @Column(name = "theoretical_net_usdt", precision = 30, scale = 12)
    private BigDecimal theoreticalNetUsdt;
    @Column(name = "funding_fee_usdt", precision = 30, scale = 12)
    private BigDecimal fundingFeeUsdt;
    public String getExitPolicyJson() { return exitPolicyJson; }
    public void setExitPolicyJson(String value) {
        exitPolicyJson = value;
        if (value != null && executionFillAuditComplete == null) executionFillAuditComplete = false;
    }
    public BigDecimal getInitialStopPrice() { return initialStopPrice; }
    public void setInitialStopPrice(BigDecimal value) { initialStopPrice = value; }
    public BigDecimal getReferenceEntryPrice() { return referenceEntryPrice; }
    public void setReferenceEntryPrice(BigDecimal value) { referenceEntryPrice = value; }
    public BigDecimal getInitialNotionalUsdt() { return initialNotionalUsdt; }
    public void setInitialNotionalUsdt(BigDecimal value) { initialNotionalUsdt = value; }
    public BigDecimal getTp3Price() { return tp3Price; }
    public void setTp3Price(BigDecimal value) { tp3Price = value; }
    public BigDecimal getConfirmedStopSize() { return confirmedStopSize; }
    public void setConfirmedStopSize(BigDecimal value) { confirmedStopSize = value; }
    public BigDecimal getActualEntryFeeUsdt() { return actualEntryFeeUsdt; }
    public void setActualEntryFeeUsdt(BigDecimal value) { actualEntryFeeUsdt = value; }
    public BigDecimal getTheoreticalNetUsdt() { return theoreticalNetUsdt; }
    public void setTheoreticalNetUsdt(BigDecimal value) { theoreticalNetUsdt = value; }
    public BigDecimal getFundingFeeUsdt() { return fundingFeeUsdt; }
    public void setFundingFeeUsdt(BigDecimal value) { fundingFeeUsdt = value; }

    @Column(name = "initial_risk", precision = 20, scale = 8)
    private BigDecimal initialRisk;
    @Column(name = "tp2_price", precision = 20, scale = 8)
    private BigDecimal tp2Price;
    @Column(name = "protection_stage", nullable = false)
    private int protectionStage;
    @Column(name = "journal_open_mode", length = 12)
    private String journalOpenMode;
    @Column(name = "journal_open", columnDefinition = "TEXT")
    private String journalOpen;

    public void queueOpenReceipt(String mode, String body) {
        journalOpenMode = body == null ? null : mode;
        journalOpen = body;
    }

    @Column(name = "journal_exit_mode", length = 12)
    private String journalExitMode;
    @Column(name = "journal_exit", columnDefinition = "TEXT")
    private String journalExit;

    public void queueExitReceipt(String mode, String body) {
        journalExitMode = body == null ? null : mode;
        journalExit = body;
    }

    @Column(name = "entry_client_id", length = 32)
    private String entryClientId;

    @Column(name = "protection_status", length = 40)
    private String protectionStatus;
    @Column(name = "confirmed_stop_price", precision = 20, scale = 8)
    private BigDecimal confirmedStopPrice;
    @Column(name = "attached_algo_id", length = 64)
    private String attachedAlgoId;
    @Column(name = "attachment_terminal", nullable = false)
    private boolean attachmentTerminal;
    @Column(name = "attached_exit_fill", precision = 20, scale = 8)
    private BigDecimal attachedExitFill;
    BigDecimal getAttachedExitFill() { return attachedExitFill; }
    void setAttachedExitFill(BigDecimal value) { attachedExitFill = value; }
    public String getAttachedAlgoId() { return attachedAlgoId; }
    public void setAttachedAlgoId(String value) { attachedAlgoId = value; }
    public boolean isAttachmentTerminal() { return attachmentTerminal; }
    public void setAttachmentTerminal(boolean value) { attachmentTerminal = value; }
    public String getProtectionStatus() { return protectionStatus; }
    public void setProtectionStatus(String value) { protectionStatus = value; }
    public BigDecimal getConfirmedStopPrice() { return confirmedStopPrice; }
    public void setConfirmedStopPrice(BigDecimal value) { confirmedStopPrice = value; }

    public BigDecimal getInitialRisk() { return initialRisk; }
    public void setInitialRisk(BigDecimal value) { initialRisk = value; }
    public BigDecimal getTp2Price() { return tp2Price; }
    public void setTp2Price(BigDecimal value) { tp2Price = value; }
    public int getProtectionStage() { return protectionStage; }
    public void setProtectionStage(int value) { protectionStage = value; }
    public String getEntryClientId() { return entryClientId; }
    public void setEntryClientId(String value) { entryClientId = value; }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getAgentId() { return agentId; }
    public void setAgentId(Long agentId) { this.agentId = agentId; }
    public String getUserName() { return userName; }
    public void setUserName(String userName) { this.userName = userName; }
    public String getSymbol() { return symbol; }
    public void setSymbol(String symbol) { this.symbol = symbol; }
    public String getDirection() { return direction; }
    public void setDirection(String direction) { this.direction = direction; }
    public String getOrderId() { return orderId; }
    public void setOrderId(String orderId) { this.orderId = orderId; }
    public BigDecimal getMarginUsdt() { return marginUsdt; }
    public void setMarginUsdt(BigDecimal marginUsdt) { this.marginUsdt = marginUsdt; }
    public int getLeverage() { return leverage; }
    public void setLeverage(int leverage) { this.leverage = leverage; }
    public BigDecimal getContractSize() { return contractSize; }
    public void setContractSize(BigDecimal contractSize) { this.contractSize = contractSize; }
    public BigDecimal getEntryPrice() { return entryPrice; }
    public void setEntryPrice(BigDecimal entryPrice) { this.entryPrice = entryPrice; }
    public BigDecimal getTpPrice() { return tpPrice; }
    public void setTpPrice(BigDecimal tpPrice) { this.tpPrice = tpPrice; }
    public BigDecimal getSlPrice() { return slPrice; }
    public void setSlPrice(BigDecimal slPrice) { this.slPrice = slPrice; }
    public BigDecimal getExitPrice() { return exitPrice; }
    public void setExitPrice(BigDecimal exitPrice) { this.exitPrice = exitPrice; }
    public BigDecimal getRealizedPnlUsdt() { return realizedPnlUsdt; }
    public void setRealizedPnlUsdt(BigDecimal realizedPnlUsdt) { this.realizedPnlUsdt = realizedPnlUsdt; }
    public BigDecimal getFeeUsdt() { return feeUsdt == null ? BigDecimal.ZERO : feeUsdt; }
    public void setFeeUsdt(BigDecimal feeUsdt) { this.feeUsdt = feeUsdt == null ? BigDecimal.ZERO : feeUsdt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getAiModel() { return aiModel; }
    public void setAiModel(String aiModel) { this.aiModel = aiModel; }
    public String getAnalysisReason() { return analysisReason; }
    public void setAnalysisReason(String analysisReason) { this.analysisReason = analysisReason; }
    public Instant getOpenedAt() { return openedAt; }
    public void setOpenedAt(Instant openedAt) { this.openedAt = openedAt; }
    public Instant getClosedAt() { return closedAt; }
    public void setClosedAt(Instant closedAt) { this.closedAt = closedAt; }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public Instant getSettlementReceivedAt() { return settlementReceivedAt; }
    void recordSettlementReceipt(Instant receivedAt) {
        if (settlementReceivedAt == null) settlementReceivedAt = receivedAt;
    }
}

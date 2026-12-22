package com.example.quant.replay;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "market_candle_1m")
public class MarketCandle1mEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "symbol", nullable = false, length = 64)
    private String symbol;

    @Column(name = "open_time", nullable = false)
    private Instant openTime;

    @Column(name = "open_price", nullable = false, precision = 30, scale = 12)
    private BigDecimal openPrice;

    @Column(name = "high_price", nullable = false, precision = 30, scale = 12)
    private BigDecimal highPrice;

    @Column(name = "low_price", nullable = false, precision = 30, scale = 12)
    private BigDecimal lowPrice;

    @Column(name = "close_price", nullable = false, precision = 30, scale = 12)
    private BigDecimal closePrice;

    @Column(name = "volume", nullable = false, precision = 30, scale = 12)
    private BigDecimal volume;

    @Column(name = "quote_volume", precision = 30, scale = 6)
    private BigDecimal quoteVolume;

    @Column(name = "confirmed", nullable = false)
    private boolean confirmed = true;

    @Column(name = "source", nullable = false, length = 32)
    private String source = "REST";

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "value_available_at")
    private Instant valueAvailableAt;

    public boolean validOhlcv() {
        return openTime != null && openTime.isAfter(Instant.EPOCH)
                && openPrice != null && closePrice != null && lowPrice != null && highPrice != null
                && lowPrice.signum() > 0 && lowPrice.compareTo(openPrice.min(closePrice)) <= 0
                && highPrice.compareTo(openPrice.max(closePrice)) >= 0 && volume != null && volume.signum() >= 0;
    }

    public Instant getValueAvailableAt() { return valueAvailableAt; }
    public void setValueAvailableAt(Instant value) { valueAvailableAt = value; }

    public Long getId() { return id; }
    public String getSymbol() { return symbol; }
    public void setSymbol(String symbol) { this.symbol = symbol; }
    public Instant getOpenTime() { return openTime; }
    public void setOpenTime(Instant openTime) { this.openTime = openTime; }
    public BigDecimal getOpenPrice() { return openPrice; }
    public void setOpenPrice(BigDecimal openPrice) { this.openPrice = openPrice; }
    public BigDecimal getHighPrice() { return highPrice; }
    public void setHighPrice(BigDecimal highPrice) { this.highPrice = highPrice; }
    public BigDecimal getLowPrice() { return lowPrice; }
    public void setLowPrice(BigDecimal lowPrice) { this.lowPrice = lowPrice; }
    public BigDecimal getClosePrice() { return closePrice; }
    public void setClosePrice(BigDecimal closePrice) { this.closePrice = closePrice; }
    public BigDecimal getVolume() { return volume; }
    public void setVolume(BigDecimal volume) { this.volume = volume; }
    public BigDecimal getQuoteVolume() { return quoteVolume; }
    public void setQuoteVolume(BigDecimal quoteVolume) { this.quoteVolume = quoteVolume; }
    public boolean isConfirmed() { return confirmed; }
    public void setConfirmed(boolean confirmed) { this.confirmed = confirmed; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}

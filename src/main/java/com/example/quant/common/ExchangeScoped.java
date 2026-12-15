package com.example.quant.common;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;

@MappedSuperclass
public abstract class ExchangeScoped {
    public static final String UNKNOWN = "UNKNOWN";

    @Column(name = "exchange_mode", nullable = false, updatable = false, length = 16)
    private String exchangeMode = UNKNOWN;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getExchangeMode() { return exchangeMode; }
    public void setExchangeMode(String mode) { this.exchangeMode = mode; }
}

package com.example.quant.ledger;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@jakarta.persistence.IdClass(AccountLedgerSyncStateEntity.Key.class)
@Table(name = "account_ledger_sync_state")
public class AccountLedgerSyncStateEntity {
    public static class Key implements java.io.Serializable {
        public String userName;
        public String exchangeMode;

        public Key() {}
        public Key(String userName, String exchangeMode) {
            this.userName = userName;
            this.exchangeMode = exchangeMode;
        }

        @Override public boolean equals(Object other) {
            return other instanceof Key key && java.util.Objects.equals(userName, key.userName)
                    && java.util.Objects.equals(exchangeMode, key.exchangeMode);
        }
        @Override public int hashCode() { return java.util.Objects.hash(userName, exchangeMode); }
    }

    @Id
    @Column(name = "exchange_mode", length = 16)
    private String exchangeMode;
    public void setExchangeMode(String value) { exchangeMode = value; }

    @Id
    @Column(name = "user_name", length = 128)
    private String userName;
    @Column(name = "status", nullable = false, length = 32)
    private String status;
    @Column(name = "synced_at")
    private Instant syncedAt;
    @Column(name = "error_message", length = 240)
    private String errorMessage;

    public String getStatus() { return status; }
    public void setUserName(String value) { userName = value; }
    public void setStatus(String value) { status = value; }
    public void setSyncedAt(Instant value) { syncedAt = value; }
    public void setErrorMessage(String value) { errorMessage = value; }
}

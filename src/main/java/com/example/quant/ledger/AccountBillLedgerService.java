package com.example.quant.ledger;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class AccountBillLedgerService {
    private final OkxRestClient restClient;
    private final AccountBillRepository repository;
    private final ConcurrentHashMap<String, Object> ownerLocks = new ConcurrentHashMap<>();
    private AccountLedgerSyncStateRepository syncStates;

    public AccountBillLedgerService(OkxRestClient restClient, AccountBillRepository repository) {
        this.restClient = restClient;
        this.repository = repository;
    }

    @Autowired(required = false)
    void configureSyncStates(AccountLedgerSyncStateRepository syncStates) {
        this.syncStates = syncStates;
    }

    public SyncResult syncRecent() {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        Object lock = ownerLocks.computeIfAbsent(owner, k -> new Object());
        synchronized (lock) {
            return syncRecentLocked(owner);
        }
    }

    private SyncResult syncRecentLocked(String owner) {
        int saved = 0;
        try {
            JsonNode data = restClient.privateGet("/api/v5/account/bills-archive?instType=SWAP&limit=100").path("data");
            if (!data.isArray()) {
                throw new IllegalStateException("OKX_BILLS_DATA_INVALID");
            }
            saved = saveBills(owner, data);
            saveState(owner, "RECENT_WINDOW_SYNCED", null);
            return new SyncResult("RECENT_WINDOW_SYNCED", saved, null);
        } catch (RuntimeException ex) {
            try {
                saveState(owner, "FAILED", compact(ex.getMessage()));
            } catch (RuntimeException ignored) {
                // The failed return value is authoritative when the state store itself is unavailable.
            }
            return new SyncResult("FAILED", saved, compact(ex.getMessage()));
        }
    }

    /** Refresh the full Shanghai-day funding window before accepting additional exposure. */
    public void refreshFunding(String owner, String mode, Instant start) {
        if (!exchangeMode().equals(mode) || !AuthUserContext.currentUsername().filter(owner::equals).isPresent())
            throw new IllegalStateException("FUNDING_SCOPE_MISMATCH");
        synchronized (ownerLocks.computeIfAbsent(owner, ignored -> new Object())) {
            String path = "/api/v5/account/bills-archive?instType=SWAP&type=8&limit=100&begin=" + start.toEpochMilli();
            String cursor = "";
            for (int page = 0; page < 10; page++) {
                String url = cursor.isEmpty() ? path : path + "&after=" + OkxRestClient.encode(cursor);
                JsonNode data = restClient.privateGet(url).path("data");
                if (!data.isArray()) throw new IllegalStateException("FUNDING_PAGE_UNKNOWN");
                for (JsonNode item : data) {
                    if (!"FUNDING".equals(category(text(item, "type"), text(item, "subType")))
                            || text(item, "pnl").isBlank() || text(item, "instId").isBlank())
                        throw new IllegalStateException("FUNDING_BILL_INCOMPLETE");
                }
                saveBills(owner, data);
                if (data.size() < 100) return;
                String last = text(data.get(data.size() - 1), "billId");
                if (last.isBlank() || last.equals(cursor)) break;
                cursor = last;
            }
            throw new IllegalStateException("FUNDING_WINDOW_INCOMPLETE");
        }
    }

    private int saveBills(String owner, JsonNode data) {
        int saved = 0;
        Set<String> seenBillIds = new HashSet<>();
        for (JsonNode item : data) {
            String billId = text(item, "billId");
            Instant billTime = time(text(item, "ts"));
            if (billId.isBlank() || billTime == null) throw new IllegalStateException("INVALID_BILL_ID_OR_TIME");
            if (!seenBillIds.add(billId)
                    || repository.findByUserNameAndBillIdAndExchangeMode(owner, billId, exchangeMode()).isPresent()) {
                continue;
            }
            AccountBillEntity row = new AccountBillEntity();
            row.setUserName(owner);
            row.setExchangeMode(exchangeMode());
            row.setBillId(billId);
            row.setType(text(item, "type"));
            row.setSubType(text(item, "subType"));
            row.setCategory(category(text(item, "type"), text(item, "subType")));
            row.setCurrency(text(item, "ccy"));
            row.setInstId(text(item, "instId"));
            row.setOrdId(text(item, "ordId"));
            row.setClOrdId(text(item, "clOrdId"));
            row.setTradeId(text(item, "tradeId"));
            row.setPnl(decimal(item, "pnl"));
            row.setFee(decimal(item, "fee"));
            row.setBalanceChange(decimal(item, "balChg"));
            row.setBillTime(billTime);
            try {
                repository.saveAndFlush(row);
                saved++;
            } catch (DataIntegrityViolationException conflict) {
                if (repository.findByUserNameAndBillIdAndExchangeMode(owner, billId, exchangeMode()).isEmpty())
                    throw conflict;
            }
        }
        return saved;
    }

    private void saveState(String owner, String status, String error) {
        if (syncStates == null) {
            return;
        }
        AccountLedgerSyncStateEntity row = syncStates.findById(new AccountLedgerSyncStateEntity.Key(owner, exchangeMode())).orElseGet(AccountLedgerSyncStateEntity::new);
        row.setUserName(owner);
        row.setExchangeMode(exchangeMode());
        row.setStatus(status);
        row.setSyncedAt(Instant.now());
        row.setErrorMessage(error);
        syncStates.save(row);
    }

    private static String category(String type, String subType) {
        if ("8".equals(type) && ("173".equals(subType) || "174".equals(subType))) {
            return "FUNDING";
        }
        return "2".equals(type) ? "TRADE" : "OTHER";
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("").trim();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        try {
            String value = text(node, field);
            return value.isBlank() ? BigDecimal.ZERO : new BigDecimal(value);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("INVALID_OKX_BILL_DECIMAL:" + field);
        }
    }

    private static Instant time(String value) {
        try {
            return value.isBlank() ? null : Instant.ofEpochMilli(Long.parseLong(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String compact(String value) {
        if (value == null || value.isBlank()) {
            return "UNKNOWN";
        }
        String compact = value.replaceAll("\\s+", " ").trim();
        return compact.substring(0, Math.min(240, compact.length()));
    }

    public record SyncResult(String status, int saved, String errorMessage) {
        public boolean ready() { return "RECENT_WINDOW_SYNCED".equals(status); }
    }

    private String exchangeMode() {
        return restClient.tradingMode() == null ? "UNKNOWN" : restClient.tradingMode().name();
    }
}

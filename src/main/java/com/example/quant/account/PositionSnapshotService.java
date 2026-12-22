package com.example.quant.account;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class PositionSnapshotService {
    private final OkxRestClient okxRestClient;
    private ExchangePositionRepository ownership;
    private TradingProperties trading;

    public PositionSnapshotService(OkxRestClient okxRestClient) {
        this.okxRestClient = okxRestClient;
    }

    @Autowired(required = false)
    void configureOwnership(ExchangePositionRepository ownership) {
        this.ownership = ownership;
    }

    @Autowired(required = false)
    void configureTrading(TradingProperties trading) {
        this.trading = trading;
    }

    public List<PositionSummary> positions() {
        // A bound trading/recovery task must distinguish an unverified snapshot from flat.
        // Preserve unbound, read-only dashboard behavior when no credentials are available.
        if (AuthUserContext.requiresBoundOkxAccount()) return verifiedPositions();
        try {
            return readPositions(trading != null && trading.mode().writesEnabled());
        } catch (IllegalStateException ex) {
            if (okxRestClient.hasCredentials()) throw ex;
            return List.of();
        }
    }

    /** A missing or malformed response can never establish a flat exchange account. */
    public List<PositionSummary> verifiedPositions() {
        return readPositions(true);
    }

    private List<PositionSummary> readPositions(boolean strict) {
        return readPositions(strict, false);
    }

    public List<PositionSummary> verifiedRiskPositions() {
        return readPositions(true, true);
    }

    private List<PositionSummary> readPositions(boolean strict, boolean preserveUnknownRisk) {
        JsonNode response = okxRestClient.privateGet("/api/v5/account/positions?instType=SWAP");
        if (response == null || strict && (!"0".equals(response.path("code").asText())
                || !response.path("data").isArray())) throw new IllegalStateException("无法确认交易所持仓");
        JsonNode data = response.path("data");
        List<PositionSummary> positions = new ArrayList<>();
        for (JsonNode item : data) {
            BigDecimal initialMargin = nullableDecimal(item, "imr");
            BigDecimal margin = effectiveMargin(nullableDecimal(item, "margin"), initialMargin);
            String instId = item.path("instId").asText();
            String posSide = item.path("posSide").asText();
            if (strict && (instId.isBlank() || item.path("mgnMode").asText().isBlank()
                    || !(posSide.equals("long") || posSide.equals("short") || posSide.equals("net")))) {
                throw new IllegalStateException("交易所持仓缺少合约、方向或保证金模式");
            }
            if (strict) PositionSideMatcher.signedSize(instId, item.path("pos").asText());
            // The risk gate counts every exchange leg, including positions outside our own lifecycle.
            OwnershipState state = preserveUnknownRisk ? new OwnershipState("NOT_RECONCILED", "OWNERSHIP_UNKNOWN")
                    : ownership(instId, posSide);
            positions.add(new PositionSummary(
                    instId,
                    posSide,
                    item.path("pos").asText(),
                    decimal(item, "avgPx"),
                    preserveUnknownRisk ? nullableDecimal(item, "upl") : decimal(item, "upl"),
                    margin,
                    initialMargin,
                    item.path("mgnMode").asText(""),
                    decimal(item, "lever"),
                    decimal(item, "liqPx"),
                    decimal(item, "notionalUsd"),
                    decimal(item, "mgnRatio"),
                    trading != null && trading.mode() == TradingMode.DEMO ? "OKX_DEMO" : "OKX_REAL",
                    state.ownership(),
                    state.reason(),
                    decimal(item, "markPx"),
                    decimal(item, "last")
            ));
        }
        return positions;
    }

    private OwnershipState ownership(String instId, String posSide) {
        if (ownership == null) {
            return new OwnershipState("NOT_RECONCILED", "OWNERSHIP_UNKNOWN");
        }
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        return ownership.findByUserNameAndInstIdAndPosSideAndExchangeMode(owner, instId,
                        posSide == null || posSide.isBlank() ? "net" : posSide.trim().toLowerCase(),
                        trading == null ? "UNKNOWN" : trading.mode().name())
                .map(row -> new OwnershipState(row.getOwnership(), row.getReason()))
                .orElseGet(() -> new OwnershipState("NOT_RECONCILED", "OWNERSHIP_UNKNOWN"));
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        BigDecimal value = nullableDecimal(node, field);
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal nullableDecimal(JsonNode node, String field) {
        String value = node.path(field).asText("");
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal effectiveMargin(BigDecimal margin, BigDecimal initialMargin) {
        return margin != null && (margin.signum() > 0 || initialMargin == null) ? margin : initialMargin;
    }

    private record OwnershipState(String ownership, String reason) { }
}

package com.example.quant.okxtrade;

import com.example.quant.account.PositionSideMatcher;
import com.example.quant.account.PositionSnapshotService;

public enum OkxPositionMode {
    NET,
    LONG_SHORT;

    /**
     * For existing exposure only. If the config endpoint is unavailable, an unambiguous
     * exchange position can establish the mode. The gateway still revalidates the reduction.
     */
    public static OkxPositionMode forProtection(OkxPositionModeProvider configuration,
                                                PositionSnapshotService snapshots, String environment,
                                                String symbol, String direction, String margin) {
        try {
            var configured = configuration.positionMode();
            if (configured != null) return configured;
        } catch (RuntimeException unavailable) {
            if (Thread.currentThread().isInterrupted()) throw unavailable;
        }
        String venue = "DEMO".equals(environment) ? "OKX_DEMO" : "LIVE".equals(environment) ? "OKX_REAL" : null;
        if (venue == null || snapshots == null || margin == null || margin.isBlank()
                || !("long".equalsIgnoreCase(direction) || "short".equalsIgnoreCase(direction)))
            throw new IllegalStateException("PROTECTION_POSITION_MODE_UNCONFIRMED");
        var matches = snapshots.verifiedPositions().stream()
                .filter(row -> PositionSideMatcher.matches(symbol,direction,null,row))
                .filter(row -> margin.equalsIgnoreCase(row.marginMode())).limit(2).toList();
        if (matches.size()!=1 || !venue.equals(matches.get(0).mode()))
            throw new IllegalStateException("PROTECTION_POSITION_MODE_UNCONFIRMED");
        return "net".equalsIgnoreCase(matches.get(0).posSide()) ? NET : LONG_SHORT;
    }
}

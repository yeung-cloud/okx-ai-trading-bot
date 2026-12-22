package com.example.quant.okxtrade;

import com.example.quant.crypto.OkxRestClient;
import org.springframework.stereotype.Service;

@Service
public class OkxAccountConfigService implements OkxPositionModeProvider {
    private final OkxRestClient okxRestClient;

    public OkxAccountConfigService(OkxRestClient okxRestClient) {
        this.okxRestClient = okxRestClient;
    }

    @Override
    public OkxPositionMode positionModeForClose(String observedSide, String direction) {
        // OKX positions already identify net or hedge mode. ExposureReductionGuard separately
        // verifies the active position, mode, side and owner before the close can be sent.
        if ("long".equals(direction) || "short".equals(direction)) {
            if ("net".equals(observedSide)) return OkxPositionMode.NET;
            if (direction.equals(observedSide)) return OkxPositionMode.LONG_SHORT;
        }
        return positionMode();
    }

    @Override
    public OkxPositionMode positionMode() {
        // Manual requests may have an owner without a strict agent scope. Never cache one user's
        // position mode on the singleton, including across a rebind by the same user.
        var response = okxRestClient.privateGet("/api/v5/account/config");
        if (response == null || !"0".equals(response.path("code").asText())
                || !response.path("data").isArray() || response.path("data").size() != 1)
            throw new IllegalStateException("OKX account position mode unavailable");
        return switch (response.path("data").path(0).path("posMode").asText()) {
            case "net_mode" -> OkxPositionMode.NET;
            case "long_short_mode" -> OkxPositionMode.LONG_SHORT;
            default -> throw new IllegalStateException("Unknown OKX account position mode");
        };
    }
}

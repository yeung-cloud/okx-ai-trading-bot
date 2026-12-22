package com.example.quant.okxtrade;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OkxAccountConfigServiceTest {
    private static final String CONFIG = "/api/v5/account/config";
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private final OkxAccountConfigService service = new OkxAccountConfigService(rest);
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest @ValueSource(strings={"flat","wrong","changed","ambiguous","margin","negative","unknown","short"})
    void protectionFallbackNeedsOneMatchingFreshPosition(String condition) {
        var snapshots = mock(com.example.quant.account.PositionSnapshotService.class);
        var position = new com.example.quant.account.dto.PositionSummary(
                "BTC-USDT-SWAP","short".equals(condition) ? "short" : "net",
                "changed".equals(condition) ? "1" : "-1",null,null,null,null,
                "margin".equals(condition) ? "cross" : "isolated",null,null,null,null,
                "wrong".equals(condition) ? "OKX_REAL" : "OKX_DEMO");
        when(snapshots.verifiedPositions()).thenReturn(switch(condition) {
            case "ambiguous" -> java.util.List.of(position,position);
            case "flat" -> java.util.List.of();
            default -> java.util.List.of(position);
        });
        java.util.function.Supplier<OkxPositionMode> mode = () -> OkxPositionMode.forProtection(service,snapshots,
                "unknown".equals(condition) ? "UNKNOWN" : "DEMO","BTC-USDT-SWAP","short","isolated");
        if ("negative".equals(condition)) assertThat(mode.get()).isEqualTo(OkxPositionMode.NET);
        else if ("short".equals(condition)) assertThat(mode.get()).isEqualTo(OkxPositionMode.LONG_SHORT);
        else assertThatThrownBy(mode::get).hasMessageContaining("PROTECTION_POSITION_MODE_UNCONFIRMED");
    }

    @Test void unconfirmedOrMismatchedCloseSideStillRequiresTheAccountMode() {
        when(rest.privateGet(CONFIG)).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> service.positionModeForClose("net",null)).hasMessage("unavailable");
        assertThatThrownBy(() -> service.positionModeForClose("short","long")).hasMessage("unavailable");
        assertThatThrownBy(() -> service.positionModeForClose(null,"short")).hasMessage("unavailable");
        verify(rest,times(3)).privateGet(CONFIG);
    }

    @Test void manualAccountAndReplacementCannotInheritThePreviousPositionMode() throws Exception {
        var net = mapper.readTree("{\"code\":\"0\",\"data\":[{\"posMode\":\"net_mode\"}]}");
        var hedge = mapper.readTree("{\"code\":\"0\",\"data\":[{\"posMode\":\"long_short_mode\"}]}");
        when(rest.privateGet(CONFIG)).thenReturn(hedge,net,hedge);
        assertThat(AuthUserContext.callAs("a",service::positionMode)).isEqualTo(OkxPositionMode.LONG_SHORT);
        assertThat(AuthUserContext.callAs("b",service::positionMode)).isEqualTo(OkxPositionMode.NET);
        assertThat(AuthUserContext.callAs("b",service::positionMode)).isEqualTo(OkxPositionMode.LONG_SHORT);
        verify(rest,times(3)).privateGet(CONFIG);
    }

    @ParameterizedTest @ValueSource(strings={
            "{\"code\":\"0\",\"data\":[{\"posMode\":\"unknown\"}]}",
            "{\"code\":\"1\",\"data\":[{\"posMode\":\"net_mode\"}]}",
            "{\"code\":\"0\",\"data\":[{},{}]}", "null"})
    void absentOrConflictingModeIsNotAnApprovalToTradeNet(String payload) throws Exception {
        when(rest.privateGet(CONFIG)).thenReturn(mapper.readTree(payload));
        assertThatThrownBy(() -> AuthUserContext.callAs("a",service::positionMode)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AuthUserContext.withBoundOkxAccount("a",service::positionMode)).isInstanceOf(IllegalStateException.class);
    }
}

package com.example.quant.agent.platform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PublicQuoteProfileTest {
    @Test void normalTestRunsNeverStartTheNetworkProbe() {
        assertThrows(IllegalArgumentException.class, () -> PublicQuoteProfile.main(new String[0]));
        assertThrows(IllegalArgumentException.class, () -> PublicQuoteProfile.main(new String[]{"--public-only","LIVE"}));
    }

    @ParameterizedTest @ValueSource(strings={
            "/api/v5/account/balance", "/api/v5/market/books?instId=BTC-USDT-SWAP&sz=50&extra=x",
            "/api/v5/trade/order", "https://other.invalid/",
            "/api/v5/public/mark-price?instType=SWAP&instId=ETH-USDT-SWAP#other"})
    void disallowsAnythingOtherThanTheExactPublicRead(String route) {
        assertThrows(IllegalArgumentException.class, () -> PublicQuoteProfile.label(route));
    }

    @ParameterizedTest @ValueSource(strings={"BTC","ETH"})
    void identifiesOnlyTheThreeTimedPaths(String coin) {
        assertEquals("book",PublicQuoteProfile.label("/api/v5/market/books?instId="+coin+"-USDT-SWAP&sz=50"));
        assertEquals("mark",PublicQuoteProfile.label("/api/v5/public/mark-price?instType=SWAP&instId="+coin+"-USDT-SWAP"));
        assertEquals("tier",PublicQuoteProfile.label(
                "/api/v5/public/position-tiers?instType=SWAP&tdMode=isolated&instFamily="+coin+"-USDT"));
    }
}

package com.example.quant.okxtrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class OkxInstrumentRulesServiceTest {
    private static final String BULK_PATH = "/api/v5/public/instruments?instType=SWAP";
    private static final String SINGLE_PATH = "/api/v5/public/instruments?instType=SWAP&instId=BTC-USDT-SWAP";

    @Test
    void nearExpiryRefreshDoesNotBlockValidReadersOrPublishItsPartialResult() throws Exception {
        var mapper = new ObjectMapper();
        var client = mock(OkxRestClient.class);
        var now = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-01-10T10:10:00Z"));
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var updated = new java.util.concurrent.CountDownLatch(1);
        when(client.tradingMode()).thenReturn(com.example.quant.config.TradingMode.DEMO);
        when(client.publicGet(BULK_PATH)).thenReturn(mapper.readTree(bulkInstrumentJson("1")))
                .thenAnswer(invocation -> {
                    started.countDown();
                    assertThat(release.await(4, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    updated.countDown();
                    return mapper.readTree(bulkInstrumentJson("2"));
                });
        var reader = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var service = new OkxInstrumentRulesService(client,Duration.ofHours(1),now::get)) {
            service.refreshRules();
            verify(client,org.mockito.Mockito.never()).publicGet(BULK_PATH);
            assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("1");
            var original = service.metadata("BTC-USDT-SWAP");
            assertThat(original.environment()).isEqualTo("DEMO");
            assertThat(original.account()).isEqualTo("PUBLIC");
            assertThat(original.validUntil()).isEqualTo(now.get().plusSeconds(3600));
            now.set(now.get().plusSeconds(3550));
            service.rules("BTC-USDT-SWAP");
            service.refreshRules();
            assertThat(started.await(2,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            service.refreshRules();
            var inFlight = reader.submit(() -> service.rules("BTC-USDT-SWAP"));
            assertThat(inFlight.get(1,java.util.concurrent.TimeUnit.SECONDS).contractValue()).isEqualByComparingTo("1");
            release.countDown();
            assertThat(updated.await(2,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            now.set(now.get().plusSeconds(60));
            assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("2");
            assertThat(service.metadata("BTC-USDT-SWAP").version()).isGreaterThan(original.version());
            verify(client,times(2)).publicGet(BULK_PATH);
        } finally {
            release.countDown();
            reader.shutdownNow();
        }
    }

    @Test
    void failedRefreshCannotExtendTheOriginalDeadlineOrApproveAnExpiredEntry() throws Exception {
        var client = mock(OkxRestClient.class);
        var now = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        when(client.publicGet(BULK_PATH)).thenReturn(new ObjectMapper().readTree(bulkInstrumentJson("1")))
                .thenThrow(new IllegalStateException("unavailable"));
        when(client.publicGet(SINGLE_PATH)).thenThrow(new IllegalStateException("unavailable"));
        try (var service=new OkxInstrumentRulesService(client, Duration.ofMinutes(1),now::get)) {
            service.rules("BTC-USDT-SWAP");
            now.set(now.get().plusSeconds(60));
            assertThat(service.metadata("BTC-USDT-SWAP").freshAt(now.get())).isFalse();
            assertThatThrownBy(() -> service.rules("BTC-USDT-SWAP")).hasMessageContaining("无法加载");
            verify(client).publicGet(SINGLE_PATH);
        }
    }

    @Test
    void exchangeFailuresCannotPublishNonSuccessPayloadsWithValidLookingRows() throws Exception {
        var bad = new ObjectMapper().readTree(bulkInstrumentJson("1").replace("\"code\":\"0\"","\"code\":\"50011\""));
        var client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenReturn(bad);
        when(client.publicGet(SINGLE_PATH)).thenReturn(bad);
        try (var service=new OkxInstrumentRulesService(client)) {
            assertThatThrownBy(() -> service.rules("BTC-USDT-SWAP")).hasMessageContaining("无法加载");
            assertThat(service.metadata("BTC-USDT-SWAP")).isNull();
        }
    }

    @Test
    void failedBulkParsingNeverLeaksAPartiallyLoadedContract() throws Exception {
        var mapper = new ObjectMapper();
        var client = mock(OkxRestClient.class);
        var malformed = mapper.readTree(bulkInstrumentJson("900"));
        var data = (com.fasterxml.jackson.databind.node.ArrayNode) malformed.path("data");
        var invalid = (com.fasterxml.jackson.databind.node.ObjectNode) data.get(0).deepCopy();
        data.add(invalid.put("instId", "ETH-USDT-SWAP").put("ctVal","bad"));
        when(client.publicGet(BULK_PATH)).thenReturn(malformed);
        when(client.publicGet(SINGLE_PATH)).thenReturn(mapper.readTree(bulkInstrumentJson("1")));
        var service = new OkxInstrumentRulesService(client);
        assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("1");
        verify(client).publicGet(SINGLE_PATH);
    }

    @Test
    void cachedExchangeMetadataIdentifiesOnlyLiveCryptoUsdtSwaps() throws Exception {
        var mapper = new ObjectMapper();
        var client = mock(OkxRestClient.class);
        var root = mapper.createObjectNode();
        root.put("code", "0");
        var rows = root.putArray("data");
        var template = mapper.readTree(bulkInstrumentJson("1")).path("data").get(0);
        for (String[] asset : new String[][] {
                {"BTC-USDT-SWAP", "1", "live"}, {"ANTHROPIC-USDT-SWAP", "3", "live"},
                {"XAU-USDT-SWAP", "4", "live"}, {"UNKNOWN-USDT-SWAP", "", "live"},
                {"HALTED-USDT-SWAP", "1", "suspend"}, {"BTC-USD-SWAP", "1", "live"}}) {
            var row = (com.fasterxml.jackson.databind.node.ObjectNode) template.deepCopy();
            row.put("instId", asset[0]).put("instCategory", asset[1]).put("state", asset[2]);
            rows.add(row);
        }
        when(client.publicGet(BULK_PATH)).thenReturn(root);
        var service = new OkxInstrumentRulesService(client);

        assertThat(service.liveCryptoUsdtSwapIds(null)).containsExactly("BTC-USDT-SWAP");
        assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("1");
        verify(client, times(1)).publicGet(BULK_PATH);
    }

    @Test
    void observingPublicUniverseNeverWarmsOrReplacesTradingRules() throws Exception {
        var mapper = new ObjectMapper();
        var client = mock(OkxRestClient.class);
        var timeout = Duration.ofSeconds(5);
        var publicRows = mapper.readTree(bulkInstrumentJson("1"));
        var row = (com.fasterxml.jackson.databind.node.ObjectNode) publicRows.path("data").get(0);
        row.put("instCategory","1").put("state","live");
        when(client.publicGet(BULK_PATH, timeout)).thenReturn(publicRows);
        var tradeRows = mapper.readTree(bulkInstrumentJson("2"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)tradeRows.path("data").get(0))
                .put("instCategory","1").put("state","live");
        when(client.publicGet(BULK_PATH)).thenReturn(tradeRows);
        var rules = new OkxInstrumentRulesService(client);
        assertThat(rules.observedCryptoUsdtSwapIds(timeout)).containsExactly("BTC-USDT-SWAP");
        assertThat(rules.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("2");
        assertThat(rules.observedCryptoUsdtSwapIds(timeout)).containsExactly("BTC-USDT-SWAP");
        verify(client, times(1)).publicGet(BULK_PATH,timeout);
        verify(client, times(1)).publicGet(BULK_PATH);
    }

    @Test
    void failsClosedWhenOkxInstrumentRulesCannotBeLoaded() {
        OkxRestClient client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenThrow(new IllegalStateException("network unavailable"));
        when(client.publicGet(SINGLE_PATH)).thenThrow(new IllegalStateException("network unavailable"));

        assertThatThrownBy(() -> new OkxInstrumentRulesService(client).rules("BTC-USDT-SWAP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法加载OKX合约规则");
    }

    @Test
    void rejectsIncompleteInstrumentMetadataInsteadOfInventingDefaults() throws Exception {
        OkxRestClient client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenReturn(new ObjectMapper().readTree("""
                {"code":"0","data":[]}
                """));
        when(client.publicGet(SINGLE_PATH)).thenReturn(new ObjectMapper().readTree("""
                {"code":"0","data":[{"instId":"BTC-USDT-SWAP","instType":"SWAP","ctValCcy":"BTC"}]}
                """));

        assertThatThrownBy(() -> new OkxInstrumentRulesService(client).rules("BTC-USDT-SWAP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("规则字段无效");
    }

    @Test
    void rejectsMetadataForUnexpectedInstrument() throws Exception {
        OkxRestClient client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenReturn(new ObjectMapper().readTree("""
                {"code":"0","data":[]}
                """));
        when(client.publicGet(SINGLE_PATH)).thenReturn(new ObjectMapper().readTree("""
                {"code":"0","data":[{"instId":"BTC-USDT","instType":"SPOT","ctVal":"1","ctValCcy":"BTC","lotSz":"1","minSz":"1","tickSz":"0.1"}]}
                """));

        assertThatThrownBy(() -> new OkxInstrumentRulesService(client).rules("BTC-USDT-SWAP"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法加载OKX合约规则");
    }

    @Test
    void expiredSymbolMetadataIsRefetched() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        OkxRestClient client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenReturn(
                mapper.readTree(bulkInstrumentJson("1")),
                mapper.readTree(bulkInstrumentJson("2"))
        );
        OkxInstrumentRulesService service = new OkxInstrumentRulesService(client, Duration.ZERO);

        assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("1");
        assertThat(service.rules("BTC-USDT-SWAP").contractValue()).isEqualByComparingTo("2");
        verify(client, times(2)).publicGet(BULK_PATH);
    }

    @Test
    void bulkCacheHitAvoidsSingleInstrumentRequests() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        OkxRestClient client = mock(OkxRestClient.class);
        when(client.publicGet(BULK_PATH)).thenReturn(mapper.readTree(bulkInstrumentJson("1")));
        OkxInstrumentRulesService service = new OkxInstrumentRulesService(client);

        service.rules("BTC-USDT-SWAP");
        service.rules("BTC-USDT-SWAP");

        verify(client, times(1)).publicGet(BULK_PATH);
        verify(client, org.mockito.Mockito.never()).publicGet(SINGLE_PATH);
    }

    private static String bulkInstrumentJson(String contractValue) {
        return "{\"code\":\"0\",\"data\":[{\"instId\":\"BTC-USDT-SWAP\",\"instType\":\"SWAP\","
                + "\"ctVal\":\"" + contractValue + "\",\"ctValCcy\":\"BTC\",\"lotSz\":\"1\","
                + "\"minSz\":\"1\",\"tickSz\":\"0.1\"}]}";
    }
}

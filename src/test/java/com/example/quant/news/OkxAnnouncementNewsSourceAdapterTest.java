package com.example.quant.news;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.market.MarketType;
import com.example.quant.news.dto.NewsItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OkxAnnouncementNewsSourceAdapterTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static void configure(OkxAnnouncementNewsSourceAdapter adapter,
                                  com.example.quant.latency.ExecutionPulse pulse) {
        adapter.prepareRisk(new com.example.quant.config.ContractProperties(
                        true, "OKX", 60, "SWAP", "USDT", null, null, null, null, 0, null, null, null, null, null, false),
                new com.example.quant.config.TradingProperties(
                        com.example.quant.config.TradingMode.DEMO, true, 60, false), pulse);
    }

    @Test void oneRefreshForAnEntireBurstAndFailedRefreshNeverExtendsTheFiveMinuteCoverage() throws Exception {
        var now = java.time.Instant.parse("2026-12-21T12:00:00Z");
        var clock = new java.util.concurrent.atomic.AtomicReference<>(now);
        var started = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pulse = new com.example.quant.latency.ExecutionPulse();
        pulse.observe(new com.example.quant.latency.ExecutionPulse.Observer() {
            @Override public void count(String event) {
                if (event.equals("delisting_failed")) finished.countDown();
            }
        });
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var response = JSON.readTree("{\"code\":\"0\",\"data\":[]}");
        var client = new OkxRestClient() {
            @Override public JsonNode publicGet(String path) {
                if (calls.incrementAndGet() == 1) return response;
                started.countDown();
                try { release.await(3, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                throw new IllegalStateException("INJECTED_TIMEOUT");
            }
        };
        try (var adapter = new OkxAnnouncementNewsSourceAdapter(client, clock::get)) {
            configure(adapter, pulse);
            adapter.search(MarketType.OKX_SWAP, "BTC", "", List.of(), 10, 24);
            var service = new com.example.quant.crypto.ContractNewsAnalysisService(
                    new NewsSearchService(adapter), new com.example.quant.config.AgentProperties());
            clock.set(now.plusSeconds(298));
            adapter.prefetch();
            assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            for (int i=0; i<100; i++) {
                adapter.prefetch();
                assertThat(service.analyze("BTC-USDT-SWAP").newsRiskLevel()).isEqualTo("LOW");
            }
            release.countDown();
            assertThat(finished.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(service.analyze("BTC-USDT-SWAP").newsRiskLevel()).isEqualTo("LOW");
            clock.set(now.plusSeconds(300));
            assertThat(service.analyze("BTC-USDT-SWAP").newsRiskLevel()).isEqualTo("UNKNOWN");
            assertThat(calls.get()).isEqualTo(2);
        } finally { release.countDown(); }
    }

    @Test void riskLookupsUseTheLastFreshSnapshotEvenWhenPublicRefreshIsStuck() throws Exception {
        var base = java.time.Instant.parse("2026-12-21T12:00:00Z");
        var clock = new java.util.concurrent.atomic.AtomicReference<>(base);
        var inside = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var response = JSON.readTree("""
                {"code":"0","data":[{"details":[{"title":"Exchange to delist ETH","pTime":"%d"}]}]}
                """.formatted(base.minusSeconds(30).toEpochMilli()));
        var client = new OkxRestClient() {
            @Override public JsonNode publicGet(String path) {
                if (calls.incrementAndGet() == 1) return response;
                try {
                    inside.countDown();
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                throw new IllegalStateException("INJECTED_TIMEOUT");
            }
        };
        var adapter = new OkxAnnouncementNewsSourceAdapter(client, clock::get);
        var service = new com.example.quant.crypto.ContractNewsAnalysisService(
                new NewsSearchService(adapter), new com.example.quant.config.AgentProperties());
        configure(adapter,new com.example.quant.latency.ExecutionPulse());
        adapter.search(MarketType.OKX_SWAP, "ETH", "", List.of(), 10, 24);
        clock.set(base.plusSeconds(298));
        var slow = java.util.concurrent.Executors.newSingleThreadExecutor();
        var evaluate = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            assertThat(service.analyze("ETH-USDT-SWAP").newsRiskLevel()).isEqualTo("CRITICAL");
            assertThat(service.analyze("BTC-USDT-SWAP").newsRiskLevel()).isEqualTo("LOW");
            clock.set(base.plusSeconds(300));
            var screen = slow.submit(() -> adapter.search(MarketType.OKX_SWAP, "ETH", "", List.of(), 10, 24));
            assertThat(inside.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            var decision = evaluate.submit(() -> service.analyze("BTC-USDT-SWAP"))
                    .get(500, java.util.concurrent.TimeUnit.MILLISECONDS);
            System.out.println("SIM_ANNOUNCEMENT_BLOCKED risk_ns=" + (System.nanoTime() - start));
            assertThat(decision.newsRiskLevel()).isEqualTo("UNKNOWN");
            assertThat(decision.decision().allowTrade()).isFalse();
            assertThat(screen.isDone()).isFalse();
        } finally {
            release.countDown();
            slow.shutdownNow();
            evaluate.shutdownNow();
            adapter.close();
        }
    }

    @Test
    void returnsMatchingOfficialDelistingAnnouncementAsNegativeNews() throws Exception {
        FakeOkxRestClient client = new FakeOkxRestClient("""
                {
                  "code":"0",
                  "data":[{
                    "details":[
                      {"annType":"announcements-delistings","title":"OKX to delist GODS spot trading pairs","url":"https://www.okx.com/help/delist-gods","pTime":"1786089609991","businessPTime":"1786089600000"},
                      {"annType":"announcements-delistings","title":"OKX to delist BTC spot trading pairs","url":"https://www.okx.com/help/delist-btc","pTime":"1786089609992","businessPTime":"1786089600000"}
                    ],
                    "totalPage":"1"
                  }],
                  "msg":""
                }
                """);
        OkxAnnouncementNewsSourceAdapter adapter = new OkxAnnouncementNewsSourceAdapter(
                client);

        List<NewsItem> items = adapter.search(MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS",
                List.of("GODS-USDT-SWAP", "GODS"), 10, 24 * 365 * 10);

        assertThat(items).hasSize(1);
        assertThat(items.get(0).title()).contains("GODS");
        assertThat(items.get(0).source()).isEqualTo("OKX_OFFICIAL");
        assertThat(items.get(0).sentiment()).isEqualTo("NEGATIVE");
        assertThat(items.get(0).importanceScore()).isEqualTo(100);
        assertThat(items.get(0).riskKeywords()).contains("DELISTING");
        assertThat(client.paths()).contains("/api/v5/support/announcements?annType=announcements-delistings&page=1");
    }

    @Test
    void returnsEmptyForUnrelatedAnnouncement() throws Exception {
        FakeOkxRestClient client = new FakeOkxRestClient("""
                {"code":"0","data":[{"details":[
                  {"annType":"announcements-delistings","title":"OKX to delist ABC spot trading pairs","url":"https://example.test/abc","pTime":"1786089609991"}
                ]}],"msg":""}
                """);
        OkxAnnouncementNewsSourceAdapter adapter = new OkxAnnouncementNewsSourceAdapter(
                client);

        assertThat(adapter.search(MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS",
                List.of("GODS-USDT-SWAP", "GODS"), 10, 24 * 365 * 10)).isEmpty();
    }

    @Test
    void rejectsNonSuccessBusinessCodeInsteadOfReturningSuccessfulEmptyResult() throws Exception {
        OkxAnnouncementNewsSourceAdapter adapter = new OkxAnnouncementNewsSourceAdapter(
                new FakeOkxRestClient("{\"code\":\"50001\",\"data\":[],\"msg\":\"unavailable\"}"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.search(
                        MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("code=50001");
    }

    @Test
    void rejectsMalformedSuccessPayloadInsteadOfTreatingItAsNoMatch() throws Exception {
        OkxAnnouncementNewsSourceAdapter adapter = new OkxAnnouncementNewsSourceAdapter(
                new FakeOkxRestClient("{\"code\":\"0\",\"data\":{}}"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.search(
                        MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payload");
    }

    @Test
    void propagatesTransportFailureSoAnalysisCanMarkDataUnavailable() {
        OkxAnnouncementNewsSourceAdapter adapter = new OkxAnnouncementNewsSourceAdapter(new OkxRestClient() {
            @Override
            public JsonNode publicGet(String requestPath) {
                throw new IllegalStateException("timeout");
            }
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.search(
                        MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("timeout");
    }

    @Test
    void cachesOnlySuccessfulFetchesWithoutRefreshingFailedFetchAge() throws Exception {
        FakeOkxRestClient success = new FakeOkxRestClient("{\"code\":\"0\",\"data\":[]}");
        OkxAnnouncementNewsSourceAdapter successfulAdapter = new OkxAnnouncementNewsSourceAdapter(success);
        successfulAdapter.search(MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24);
        successfulAdapter.search(MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24);
        assertThat(success.callCount()).isEqualTo(1);

        FakeOkxRestClient failure = new FakeOkxRestClient("{\"code\":\"50001\",\"data\":[]}");
        OkxAnnouncementNewsSourceAdapter failedAdapter = new OkxAnnouncementNewsSourceAdapter(failure);
        for (int attempt = 0; attempt < 2; attempt++) {
            org.assertj.core.api.Assertions.catchThrowable(() -> failedAdapter.search(
                    MarketType.OKX_SWAP, "GODS-USDT-SWAP", "GODS", List.of("GODS"), 10, 24));
        }
        assertThat(failure.callCount()).isEqualTo(2);
    }

    private static final class FakeOkxRestClient extends OkxRestClient {
        private final JsonNode response;
        private final java.util.ArrayList<String> paths = new java.util.ArrayList<>();

        private FakeOkxRestClient(String response) throws Exception {
            this.response = JSON.readTree(response);
        }

        @Override
        public JsonNode publicGet(String requestPath) {
            paths.add(requestPath);
            return response;
        }

        private List<String> paths() {
            return paths;
        }

        private int callCount() {
            return paths.size();
        }
    }
}

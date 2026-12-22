package com.example.quant.research.shadow.flow;

import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.scout.MarketScout;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static com.example.quant.research.shadow.flow.FlowFeedTest.*;
import static com.example.quant.research.shadow.flow.FlowWindowTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ShadowFlowServiceTest {
    private final MarketScout scout = mock(MarketScout.class);
    private final TestClock clock = new TestClock();
    private final RealtimeProperties properties = new RealtimeProperties();
    private final List<ShadowFlowService> services = new ArrayList<>();
    private final List<URI> destinations = new CopyOnWriteArrayList<>();
    private final List<WebSocket.Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<WebSocket> sockets = new CopyOnWriteArrayList<>();
    private final List<String> writes = new CopyOnWriteArrayList<>();

    private static final class TestClock extends Clock {
        volatile Instant now = T;
        public Instant instant() { return now; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
    }

    private ShadowFlowService service(TradingMode mode, boolean enabled, boolean shadow) {
        var trading = new TradingProperties(mode, false, 1, false);
        var service = new ShadowFlowService(scout, properties, trading, JSON, enabled, shadow, clock, (uri, listener) -> {
            var socket = mock(WebSocket.class);
            when(socket.sendText(anyString(), eq(true))).thenAnswer(call -> {
                writes.add(call.getArgument(0, String.class));
                return CompletableFuture.completedFuture(socket);
            });
            listeners.add(listener);
            sockets.add(socket);
            destinations.add(uri);
            listener.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
        services.add(service);
        return service;
    }

    @AfterEach void close() {
        services.forEach(ShadowFlowService::close);
    }

    private ShadowFlowService connected(TradingMode mode, int others) {
        properties.ws().setEnabled(true);
        when(scout.frame(null)).thenAnswer(i -> frame(mode.name(), clock.instant(), others));
        var service = service(mode, true, true);
        int count = writes.size();
        service.refresh();
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> writes.size() > count);
        return service;
    }

    private void text(String message) {
        var listener = listeners.get(0);
        var socket = sockets.get(0);
        int split = message.length() / 2;
        listener.onText(socket, message.substring(0, split), false);
        listener.onText(socket, message.substring(split), true);
    }

    private void data(String channel, String row) {
        data(BTC, channel, row);
    }

    private void data(String symbol, String channel, String row) {
        text("""
                {"arg":{"channel":"%s","instId":"%s"},"data":[%s]}
                """.formatted(channel, symbol, row));
    }

    private void ack(String subscribe) throws Exception {
        for (JsonNode arg : JSON.readTree(subscribe).path("args"))
            text("{\"event\":\"subscribe\",\"arg\":" + arg + "}");
    }

    private void feed(ShadowFlowService service, int first, int seconds, String... additional) {
        for (int i = first; i < first + seconds; i++) {
            Instant time = T.plusSeconds(i).plusMillis(200);
            clock.now = time.plusMillis(5);
            data("books5", book(i, time, i * i + 5));
            data("trades", trade(i, time, "buy", i + 1));
            for (var symbol : additional) {
                data(symbol, "books5", book(i, time, i * i + 5));
                data(symbol, "trades", trade(i, time, "buy", i + 1).replace(BTC, symbol));
            }
        }
        clock.now = T.plusSeconds(first + seconds);
        service.tick();
    }

    @Test void orderFlowRecordsWaitComputationAndPublicationWithoutASecondTradingTrigger() throws Exception {
        var service = connected(TradingMode.DEMO,0);
        var pulse = new com.example.quant.latency.ExecutionPulse();
        var triggered = new AtomicInteger();
        pulse.subscribe(ignored -> triggered.incrementAndGet());
        var settings = new TradingProperties(TradingMode.DEMO,true,60,false);
        try (var meter = new com.example.quant.latency.ExecutionTelemetry(pulse,settings,
                mock(com.example.quant.latency.TimingStore.class))) {
            service.monitor(pulse);
            ack(writes.get(0));
            feed(service,0,8);
            await().atMost(3,TimeUnit.SECONDS).untilAsserted(() -> {
                assertThat(service.current().get(BTC).cvd()).isNotNull();
                var view = meter.snapshot("Alice",null);
                assertThat(view.phases()).containsKeys("flow_update","flow_queue_wait","flow_publish");
                assertThat(view.phases().get("flow_update").count()).isEqualTo(16);
                assertThat(view.queues()).extracting("name").contains("flow_feed","flow_catalog");
            });
            assertThat(triggered.get()).isZero();
        }
    }

    @Test void allSwitchesAreRequiredAndReadSideDoesNoCatalogueOrNetworkWork() {
        when(scout.frame(null)).thenReturn(frame("DEMO", T, 4));
        var noWs = service(TradingMode.DEMO, true, true);
        noWs.refresh();
        noWs.tick();
        assertThat(noWs.current()).hasSize(6);
        assertThat(noWs.current().get(BTC).status()).isEqualTo("DISABLED");
        assertThat(noWs.snapshot(BTC, T).status()).isEqualTo("DISABLED");
        properties.ws().setEnabled(true);
        for (var disabled : List.of(service(TradingMode.DEMO, false, true), service(TradingMode.DEMO, true, false),
                service(TradingMode.DISABLED, true, true))) {
            disabled.refresh();
            disabled.tick();
            assertThat(disabled.snapshot(BTC, T).status()).isEqualTo("DISABLED");
        }
        verify(scout, times(1)).frame(null);
        assertThat(destinations).isEmpty();
    }

    @Test void demoAndLiveUseOnlyTheirOwnPublicUriAndRejectPrivateOrForeignRoutes() {
        properties.ws().setDemoPublicUrl("wss://wspap.okx.com:8443/ws/v5/public");
        var demo = connected(TradingMode.DEMO, 0);
        var live = connected(TradingMode.LIVE, 0);
        assertThat(destinations).containsExactly(URI.create(properties.ws().demoPublicUrl()), URI.create(properties.ws().publicUrl()));
        assertThat(demo.current().get(BTC).venue()).isEqualTo("DEMO");
        assertThat(live.current().get(BTC).venue()).isEqualTo("LIVE");
        for (String invalid : List.of("wss://wspap.okx.com/ws/v5/public", "ws://ws.okx.com/ws/v5/public",
                "wss://ws.okx.com/ws/v5/private", "wss://ws.okx.com/ws/v5/public?other=1",
                "wss://ws.okx.com.untrusted.example/ws/v5/public")) {
            properties.ws().setPublicUrl(invalid);
            var unsafe = service(TradingMode.LIVE, true, true);
            unsafe.refresh();
            unsafe.tick();
            assertThat(unsafe.current().get(BTC).status()).isEqualTo("INVALID_ENDPOINT");
        }
        assertThat(destinations).hasSize(2);
    }

    @Test void splitPublicFramesPreserveBothClocksAndTwoMinuteHistoricalCutoff() throws Exception {
        var service = connected(TradingMode.DEMO, 0);
        var sub = JSON.readTree(writes.get(0));
        assertThat(sub.path("op").asText()).isEqualTo("subscribe");
        assertThat(sub.path("args").size()).isEqualTo(8);
        assertThat(writes.get(0)).contains("books5", "trades", "funding-rate", "open-interest")
                .doesNotContain("login", "apiKey", "orders", "positions", "account");
        ack(writes.get(0));
        feed(service, 0, 8);
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).cvd() != null
                && service.current().get(BTC).asOf().equals(T.plusSeconds(8)));
        var result = service.snapshot(BTC, T.plusMillis(6299));
        assertThat(result.asOf()).isEqualTo(T.plusSeconds(6));
        assertThat(result.observedAt()).isEqualTo(T.plusMillis(5200));
        assertThat(result.receivedAt()).isEqualTo(T.plusMillis(5205));
        assertThat(result.cvd()).isEqualTo(20.0);
        assertThat(result.bids().get(0).size()).isEqualTo(30.0);
        assertThat(service.snapshot(BTC, T.minusMillis(1)).bids()).isEmpty();
        assertThat(service.snapshot(BTC, T.plusSeconds(9)).status()).isEqualTo("FUTURE");
        assertThatThrownBy(() -> service.current().clear()).isInstanceOf(UnsupportedOperationException.class);
        clock.now = T.plusSeconds(127);
        assertThat(service.snapshot(BTC, T.plusSeconds(6)).status()).isEqualTo("EXPIRED");
        assertThat(service.current().get(BTC).bids()).isEmpty();
        verify(scout, times(1)).frame(null);
    }

    @Test void atLeastTwentyNineSecondsOfEachRotationCanUseWarmedZScoresAndAnchorsSurvive() throws Exception {
        var service = connected(TradingMode.DEMO, 100);
        var first = writes.get(0);
        assertThat(JSON.readTree(first).path("args").size()).isEqualTo(96);
        String rotating = "ALT10-USDT-SWAP";
        assertThat(first).contains(rotating);
        ack(first);
        assertThat(service.current()).hasSize(102);
        assertThat(service.current().values().stream().filter(s -> "NOT_SUBSCRIBED".equals(s.status()))).hasSize(78);
        feed(service, 0, 31, rotating);
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).ofiZ() != null
                && service.current().get(rotating).ofiZ() != null);
        assertThat(service.current().get(BTC).status()).isEqualTo("OK");
        assertThat(service.current().get(rotating).status()).isEqualTo("OK");
        feed(service, 31, 29, rotating);
        service.refresh();
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> writes.size() >= 3);
        assertThat(writes.get(1)).contains("unsubscribe", rotating).doesNotContain(BTC, ETH, "ALT0-USDT-SWAP");
        assertThat(writes.get(2)).contains("subscribe").doesNotContain(BTC, ETH, "ALT0-USDT-SWAP");
        assertThat(service.current().get(BTC).ofiZ()).isNotNull();
        assertThat(service.snapshot(BTC, T.plusSeconds(31)).cvdZ()).isNotNull();
        assertThat(service.snapshot(rotating, T.plusSeconds(31)).cvdZ()).isNotNull();
        assertThat(service.snapshot(rotating, T.plusSeconds(59)).ofiZ()).isNotNull();
        assertThat(service.current().get(rotating).status()).isEqualTo("NOT_SUBSCRIBED");
    }

    @Test void disconnectionIsImmediatelyVisibleBacksOffAndLateGenerationCannotResurrectTheBook() throws Exception {
        var service = connected(TradingMode.DEMO, 0);
        ack(writes.get(0));
        feed(service, 0, 8);
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).cvd() != null);
        clock.now = T.plusMillis(8050);
        listeners.get(0).onClose(sockets.get(0), 1006, "test");
        assertThat(service.current().get(BTC).status()).isEqualTo("DISCONNECTED");
        assertThat(service.current().get(BTC).bids()).isEmpty();
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(sockets.get(0)).abort());
        clock.now = T.plusSeconds(9);
        for (int i = 0; i < 10; i++) service.tick();
        assertThat(destinations).hasSize(1);
        clock.now = T.plusSeconds(15);
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> writes.size() == 2);
        data("books5", book(200, T.plusSeconds(15), 100));
        clock.now = T.plusSeconds(16);
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).asOf().equals(clock.now));
        assertThat(service.current().get(BTC).bids()).isEmpty();
        assertThat(service.snapshot(BTC, T.plusSeconds(7)).cvd()).isNotNull();
    }

    @Test void aSettlementBetweenSealsExpiresTheRateWithoutHidingFreshBooks() throws Exception {
        var service = connected(TradingMode.DEMO, 0);
        ack(writes.get(0));
        data("funding-rate", """
                {"ts":"%s","fundingRate":"-0.003","fundingTime":"%s"}
                """.formatted(T.toEpochMilli(), T.plusMillis(8200).toEpochMilli()));
        feed(service, 0, 8);
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).asOf().equals(T.plusSeconds(8)));
        assertThat(service.current().get(BTC).fundingRate()).isEqualTo(-0.003);
        clock.now = T.plusMillis(8300);
        var settled = service.current().get(BTC);
        assertThat(settled.bids()).hasSize(5);
        assertThat(settled.fundingRate()).isNull();
        assertThat(settled.nextFundingAt()).isNull();
        assertThat(settled.alerts()).doesNotContain("FUNDING_EXTREME");
        assertThat(settled.quality()).containsEntry("funding-rate", "STALE");
        assertThat(service.snapshot(BTC, T.plusMillis(8199)).fundingRate()).isEqualTo(-0.003);
    }

    @Test void aNewerCatalogueMustNotDisconnectAnEarlierQueuedMaintenanceTick() throws Exception {
        var service = connected(TradingMode.DEMO, 0);
        ack(writes.get(0));
        clock.now = T.plusMillis(1505);
        service.refresh();
        clock.now = T.plusMillis(1500);
        service.tick();
        clock.now = T.plusMillis(2000);
        feed(service, 2, 6);
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().get(BTC).asOf().equals(T.plusSeconds(8)));
        verify(sockets.get(0), never()).abort();
        assertThat(service.current().get(BTC).bids()).hasSize(5);
    }

    @Test void ackTimeoutHeartbeatAndOversizedTextFailClosed() throws Exception {
        var service = connected(TradingMode.DEMO, 0);
        clock.now = T.plusSeconds(14);
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(sockets.get(0)).abort());
        assertThat(service.current().get(BTC).status()).isEqualTo("ACK_TIMEOUT");

        clock.now = T.plusSeconds(30);
        var next = connected(TradingMode.DEMO, 0);
        for (JsonNode arg : JSON.readTree(writes.get(1)).path("args"))
            listeners.get(1).onText(sockets.get(1), "{\"event\":\"subscribe\",\"arg\":" + arg + "}", true);
        clock.now = T.plusSeconds(46);
        next.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> writes.contains("ping"));
        listeners.get(1).onText(sockets.get(1), "x".repeat(70_000), true);
        assertThat(next.current().get(BTC).status()).isEqualTo("TRUNCATED");
        next.tick();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(sockets.get(1)).abort());
    }

    @Test void sharedSchedulerNeverRunsTheBlockingCatalogueAndQueueIsBounded() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(scout.frame(null)).thenAnswer(call -> {
            entered.countDown();
            release.await(3, TimeUnit.SECONDS);
            return frame("DEMO", T, 0);
        });
        var service = service(TradingMode.DEMO, true, true);
        try {
            service.scheduleCatalog();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 100; i++) service.scheduleCatalog();
            assertThat(service.current()).isEmpty();
            verify(scout, times(1)).frame(null);
        } finally {
            release.countDown();
        }
        await().atMost(3, TimeUnit.SECONDS).until(() -> service.current().size() == 2);
        verify(scout, atMost(2)).frame(null);
    }

    @Test void overloadedWorkerQuarantinesInsteadOfUsingPartialTradeFlow() throws Exception {
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocking = new ObjectMapper() {
            @Override public String writeValueAsString(Object value) throws JsonProcessingException {
                writing.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
                return super.writeValueAsString(value);
            }
        };
        when(scout.frame(null)).thenReturn(frame("DEMO", T, 0));
        properties.ws().setEnabled(true);
        var trading = new TradingProperties(TradingMode.DEMO, false, 1, false);
        var socket = mock(WebSocket.class);
        var service = new ShadowFlowService(scout, properties, trading, blocking, true, true, clock, (uri, listener) -> {
            listeners.add(listener);
            listener.onOpen(socket);
            return CompletableFuture.completedFuture(socket);
        });
        services.add(service);
        service.refresh();
        service.tick();
        try {
            assertThat(writing.await(2, TimeUnit.SECONDS)).isTrue();
            // Block the worker and fill the raw text limit while the JDK callback continues returning.
            var raw = "x".repeat(64_000);
            for (int i = 0; i < 70; i++) listeners.get(0).onText(socket, raw, true);
            assertThat(service.current().get(BTC).status()).isEqualTo("TRUNCATED");
            service.tick();
        } finally {
            release.countDown();
        }
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(socket).abort());
        assertThat(service.current().get(BTC).cvd()).isNull();
        assertThat(service.current().get(BTC).status()).isEqualTo("TRUNCATED");
        verify(socket, never()).sendText(anyString(), anyBoolean());
    }

    @Test void failedHandshakeTimedOutGenerationAndLateOpenAreContained() {
        when(scout.frame(null)).thenReturn(frame("DEMO", T, 0));
        properties.ws().setEnabled(true);
        var attempts = new AtomicInteger();
        var trading = new TradingProperties(TradingMode.DEMO, false, 1, false);
        var service = new ShadowFlowService(scout, properties, trading, JSON, true, true, clock, (uri, listener) -> {
            listeners.add(listener);
            if (attempts.incrementAndGet() == 1)
                return CompletableFuture.failedFuture(new IllegalStateException("simulated"));
            return new CompletableFuture<>();
        });
        services.add(service);
        service.refresh();
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> "CONNECT_FAILED".equals(service.current().get(BTC).status()));
        for (int i = 0; i < 50; i++) service.tick();
        clock.now = T.plusSeconds(4);
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> attempts.get() == 2);
        clock.now = T.plusSeconds(13);
        service.tick();
        await().atMost(3, TimeUnit.SECONDS).until(() -> "CONNECT_TIMEOUT".equals(service.current().get(BTC).status()));
        var socket = mock(WebSocket.class);
        listeners.get(1).onOpen(socket);
        verify(socket).abort();
        verify(socket, never()).request(anyLong());
        clock.now = T.plusSeconds(16);
        service.tick();
        assertThat(attempts).hasValue(2);
    }

    @Test void rejectedBatchOrExpiredHeartbeatInvalidatesTheSession() throws Exception {
        var first = connected(TradingMode.DEMO, 0);
        text("{\"event\":\"error\",\"code\":\"60018\"}");
        await().atMost(3, TimeUnit.SECONDS).until(() -> "SUBSCRIPTION_FAILED".equals(first.current().get(BTC).status()));
        first.tick();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(sockets.get(0)).abort());
        var second = connected(TradingMode.DEMO, 0);
        for (JsonNode arg : JSON.readTree(writes.get(1)).path("args"))
            listeners.get(1).onText(sockets.get(1), "{\"event\":\"subscribe\",\"arg\":" + arg + "}", true);
        clock.now = T.plusSeconds(31);
        second.tick();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(sockets.get(1)).abort());
        assertThat(second.current().get(BTC).status()).isEqualTo("HEARTBEAT_TIMEOUT");
    }
}

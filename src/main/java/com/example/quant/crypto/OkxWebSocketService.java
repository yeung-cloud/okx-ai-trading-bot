package com.example.quant.crypto;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.realtime.live.PrivateSocketWorkers;
import com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient;
import org.springframework.beans.factory.ObjectProvider;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.okxtrade.OkxOrderEventService;
import com.example.quant.system.OkxRuntimeReconciliationService;
import com.example.quant.system.SystemControlService;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class OkxWebSocketService {
    private static final long MAX_RECONNECT_DELAY_MS = 30_000L;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(6);
    private static final class PrivateClient {
        static final HttpClient INSTANCE = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    static CompletableFuture<WebSocket> openPrivate(URI uri,WebSocket.Listener listener) {
        return PrivateClient.INSTANCE.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT).buildAsync(uri, listener);
    }
    private final OkxPrivateSession.Services services;
    private final SystemControlService systemControl;
    private final TradingReadinessService readiness;
    private volatile OkxPrivateSession current;
    private volatile PrivateSocketWorkers workers;
    private volatile PrivateAccountSnapshots snapshots;
    private ObjectProvider<OkxRealtimeMarketWebSocketClient> publicFeed;

    public OkxWebSocketService() {
        this.services = null;
        this.systemControl = null;
        this.readiness = null;
    }

    synchronized void configureLive(PrivateSocketWorkers workers, PrivateAccountSnapshots snapshots) {
        this.workers = workers;
        this.snapshots = snapshots;
    }

    @Autowired
    public OkxWebSocketService(TradingProperties tradingProperties, OkxProperties properties,
                               OkxAccountBindingService binding, OkxSigner signer, ObjectMapper objectMapper,
                               OkxOrderEventService orderEvents, OkxRuntimeReconciliationService reconciliation,
                               SystemControlService systemControl, TradingReadinessService readiness,
                               PrivateSocketWorkers workers, PrivateAccountSnapshots snapshots,
                               ObjectProvider<OkxRealtimeMarketWebSocketClient> publicFeed) {
        this(tradingProperties, properties, binding, signer, objectMapper, orderEvents, reconciliation,
                systemControl, readiness, OkxWebSocketService::openPrivate, Clock.systemUTC());
        configureLive(workers, snapshots);
        this.publicFeed = publicFeed;
    }

    OkxWebSocketService(TradingProperties tradingProperties, OkxProperties properties,
                        OkxAccountBindingService binding, OkxSigner signer, ObjectMapper objectMapper,
                        OkxOrderEventService orderEvents, OkxRuntimeReconciliationService reconciliation,
                        SystemControlService systemControl, TradingReadinessService readiness,
                        Connector connector, Clock clock) {
        this.services = new OkxPrivateSession.Services(tradingProperties == null ? TradingMode.DISABLED
                : tradingProperties.mode(), properties,binding,signer,objectMapper,orderEvents,reconciliation,connector,clock);
        this.systemControl = systemControl;
        this.readiness = readiness;
    }

    public String status() { return privateStatus(); }
    public String publicStatus() {
        var client = publicFeed == null ? null : publicFeed.getIfAvailable();
        return client == null ? "NOT_IMPLEMENTED" : client.tradingStatus();
    }

    public String privateStatus() {
        var socket = current;
        return socket == null ? "DISCONNECTED" : socket.snapshot().state();
    }

    public String privateReason() {
        var socket = current;
        if (socket != null) return socket.snapshot().reason();
        return services != null && !services.mode().writesEnabled() ? "TRADING_MODE_DISABLED" : "NOT_CONNECTED";
    }

    @Scheduled(fixedDelay = 1000L, initialDelay = 5000L)
    synchronized void maintain() {
        if (services == null || !services.mode().writesEnabled()) return;
        var owner = owner();
        if (current != null && !current.owner.equals(owner)) stop();
        if (current == null) current = new OkxPrivateSession(owner,services,() -> owner.equals(owner()),
                readiness,workers,snapshots);
        current.maintain();
    }

    @org.springframework.context.event.EventListener
    synchronized void rebound(OkxAccountBoundEvent event) {
        if (current != null && current.owner.equals(event.username())) stop();
    }

    @org.springframework.context.event.EventListener
    synchronized void unbound(OkxAccountUnboundEvent event) {
        if (current != null && current.owner.equals(event.username())) stop();
    }

    UserPrivateWebSocketPool.UserWsStatus primarySession() {
        var session = current;
        return session == null || !session.owner.equals(owner()) ? null : session.snapshot();
    }

    @jakarta.annotation.PreDestroy
    synchronized void stop() {
        if (current != null) current.retire("PRIVATE_WS_RETIRED");
        current = null;
    }

    private String owner() {
        String owner = systemControl.autoTradeOwnerUsername();
        return owner == null || owner.isBlank() ? "local-admin" : owner;
    }

    static long reconnectDelayMillis(int attempt, long baseDelayMs) {
        int shift = Math.min(Math.max(0, attempt - 1), 5);
        long exponential = Math.min(MAX_RECONNECT_DELAY_MS, baseDelayMs << shift);
        long jitterBound = Math.max(1L, exponential / 4L);
        return Math.min(MAX_RECONNECT_DELAY_MS, exponential + ThreadLocalRandom.current().nextLong(jitterBound));
    }

    @FunctionalInterface
    interface Connector {
        CompletableFuture<WebSocket> connect(URI uri, WebSocket.Listener listener);
    }

}

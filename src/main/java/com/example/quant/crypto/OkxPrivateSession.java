package com.example.quant.crypto;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.OkxAccountBindingService.OkxCredentials;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.okxtrade.OkxOrderEventService;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.realtime.live.PrivateSocketWorkers;
import com.example.quant.system.OkxRuntimeReconciliationService;
import com.example.quant.system.TradingEngineState;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;

/** The primary owner and the additional users share one handshake and reconnect state machine. */
final class OkxPrivateSession {
    private static final URI DEMO_URI = URI.create("wss://wspap.okx.com:8443/ws/v5/private");
    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(15);
    record Services(TradingMode mode, OkxProperties properties, OkxAccountBindingService binding, OkxSigner signer,
                    ObjectMapper mapper, OkxOrderEventService orders, OkxRuntimeReconciliationService reconciliation,
                    OkxWebSocketService.Connector connector, Clock clock) {}

    private final Services services;
    final String owner;
    private final BooleanSupplier authorized;
    private final TradingReadinessService readiness;
    private final PrivateSocketWorkers workers;
    private final PrivateAccountSnapshots snapshots;
    private final long heartbeatMs;
    private final long backoffMs;
    private volatile Connection connection;
    private Instant nextAttempt = Instant.EPOCH;
    private int attempt;
    private String reason = "NOT_CONNECTED";
    private OkxPrivateWebSocketState state = OkxPrivateWebSocketState.DISCONNECTED;
    private Instant lastChecked;
    private PrivateAccountSnapshots.Feed latest;
    private volatile boolean retired;

    OkxPrivateSession(String owner, Services services, BooleanSupplier authorized, TradingReadinessService readiness,
                      PrivateSocketWorkers workers, PrivateAccountSnapshots snapshots) {
        this.owner = owner;
        this.services = services;
        this.authorized = authorized;
        this.readiness = readiness;
        this.workers = workers;
        this.snapshots = snapshots;
        var ws = services.properties == null ? null : services.properties.websocket();
        heartbeatMs = ws == null ? 20_000 : Math.max(1_000,ws.heartbeatIntervalMs());
        backoffMs = ws == null ? 3_000 : Math.max(1_000,ws.reconnectDelayMs());
    }

    synchronized UserPrivateWebSocketPool.UserWsStatus snapshot() {
        return new UserPrivateWebSocketPool.UserWsStatus(owner,
                connection == null ? state.name() : connection.protocol.state().name(),
                connection == null ? reason : sessionReason(connection.protocol.reason()),lastChecked);
    }

    // Both readiness and runtime status are shared. Exchange diagnostics are private to the protocol.
    private static String sessionReason(String cause) {
        if (cause == null) return "UNKNOWN";
        if (!cause.startsWith("WS_ERROR:") && !cause.startsWith("WS_LOGIN_FAILED:")) return cause;
        var parts = cause.split(":",3);
        return parts[0] + ":" + (parts[1].matches("[0-9]{5}") ? parts[1] : "UNKNOWN");
    }

    private static String reconciliationReason(String cause) {
        if (cause == null) return "REST_RECONCILIATION_FAILED";
        if (cause.startsWith("UNMANAGED_POSITIONS:")) return "UNMANAGED_POSITIONS";
        return switch (cause) {
            case "OKX_ACCOUNT_UNBOUND", "ORDER_RECONCILIATION_FAILED", "POSITION_RECONCILIATION_FAILED",
                    "LEDGER_RECONCILIATION_FAILED", "EXCHANGE_RECONCILIATION_FAILED", "TRADING_OWNER_MISSING" -> cause;
            default -> "REST_RECONCILIATION_FAILED";
        };
    }

    synchronized void maintain() {
        if (retired || !authorized.getAsBoolean()) return;
        Instant now = services.clock.instant();
        try {
            if (connection != null) {
                connection.maintain(now);
                return;
            }
            if (now.isBefore(nextAttempt) || services.connector == null) return;
            var bound = AuthUserContext.callAs(owner,services.binding::credentials);
            if (bound.isEmpty()) {
                state = OkxPrivateWebSocketState.DISCONNECTED;
                reason = "OKX_ACCOUNT_UNBOUND";
                nextAttempt = now.plusSeconds(30);
                return;
            }
            URI uri = services.mode.demo() ? DEMO_URI : URI.create(services.properties.websocket().privateUrl());
            latest = snapshots == null ? null : snapshots.begin(owner,services.mode,services.clock);
            var next = new Connection(bound.get(), now);
            connection = next;
            services.connector.connect(uri,next).whenComplete((ws,error) -> {
                if (error != null) disconnect(next,"WS_CONNECT_FAILED");
            });
        } catch (RuntimeException ex) {
            disconnect(connection,"WS_MAINTAIN_ERROR");
        }
    }

    synchronized void retire(String cause) {
        retired = true;
        if (connection != null) disconnect(connection,cause);
        if (latest != null) latest.release();
    }

    private synchronized void disconnect(Connection expected, String cause) {
        if (connection != expected) return;
        connection = null;
        if (expected != null && expected.feed != null) expected.feed.disconnect();
        state = OkxPrivateWebSocketState.DEGRADED;
        reason = sessionReason(cause);
        nextAttempt = services.clock.instant().plusMillis(OkxWebSocketService.reconnectDelayMillis(++attempt,backoffMs));
        if (readiness != null) readiness.updateConnection(TradingEngineState.DEGRADED,reason);
        if (expected != null) {
            expected.protocol.disconnected(reason);
            if (expected.socket != null) expected.socket.abort();
        }
    }

    private final class Connection implements WebSocket.Listener, OkxPrivateWebSocketProtocol.Updates {
        final StringBuilder buffer = new StringBuilder();
        final OkxPrivateWebSocketProtocol protocol;
        final OkxCredentials bound;
        final PrivateAccountSnapshots.Feed feed = latest;
        final Instant started;
        WebSocket socket;
        Instant lastPing;
        boolean requested;
        boolean checking;
        CompletableFuture<WebSocket> writes;

        Connection(OkxCredentials bound, Instant started) {
            this.bound = bound;
            this.started = started;
            protocol = new OkxPrivateWebSocketProtocol(services.mapper,services.signer,services.orders,() -> false,
                    services.clock,owner);
            protocol.updates(this);
            protocol.markConnecting(attempt > 0);
        }

        boolean current() {
            return connection == this && !retired && authorized.getAsBoolean() && (feed == null || feed.active());
        }

        void maintain(Instant now) {
            var status = protocol.state();
            if (!current() || status == OkxPrivateWebSocketState.DEGRADED || status == OkxPrivateWebSocketState.FAILED) {
                disconnect(this,protocol.reason());
                return;
            }
            if (status != OkxPrivateWebSocketState.READY && !checking && !now.isBefore(started.plus(HANDSHAKE_TIMEOUT))) {
                disconnect(this,"PRIVATE_WS_HANDSHAKE_TIMEOUT");
                return;
            }
            if (socket == null) return;
            if (Duration.between(protocol.lastMessageAt(),now).toMillis() > heartbeatMs * 2) {
                disconnect(this,"PRIVATE_WS_STALE");
                return;
            }
            if (Duration.between(lastPing,now).toMillis() >= heartbeatMs) {
                lastPing = now;
                protocol.ping();
            }
            if (status == OkxPrivateWebSocketState.READY && (requested || lastChecked == null
                    || !now.isBefore(lastChecked.plusSeconds(30)))) bootstrap();
        }

        @Override public void onOpen(WebSocket ws) {
            synchronized (OkxPrivateSession.this) {
                if (!current() || socket != null) {
                    ws.abort();
                    return;
                }
                socket = ws;
                writes = CompletableFuture.completedFuture(ws);
                lastPing = services.clock.instant();
                ws.request(1);
                protocol.open(bound, text -> {
                    writes = writes.thenCompose(active -> active.sendText(text,true));
                    writes.whenComplete((ignored,error) -> {
                        if (error != null) disconnect(this,"WS_SEND_FAILED");
                    });
                });
            }
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            synchronized (OkxPrivateSession.this) {
                if (!current() || socket != ws) return null;
                if (data.length() > 1_048_576 - buffer.length()) {
                    disconnect(this,"PRIVATE_WS_MESSAGE_LIMIT");
                    return null;
                }
                buffer.append(data);
                if (last) {
                    String message = buffer.toString();
                    buffer.setLength(0);
                    protocol.receive(message);
                    var state = protocol.state();
                    if (state == OkxPrivateWebSocketState.FAILED || state == OkxPrivateWebSocketState.DEGRADED) {
                        disconnect(this,protocol.reason());
                        return null;
                    }
                }
                if (current()) ws.request(1);
            }
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws,int code,String reason) {
            disconnect(this,"PRIVATE_WS_DISCONNECTED:" + code);
            return null;
        }

        @Override public void onError(WebSocket ws,Throwable error) {
            disconnect(this,"PRIVATE_WS_ERROR");
        }

        private boolean bindingCurrent() {
            return current() && services.binding.credentials().filter(bound::equals).isPresent() && current();
        }

        @Override public void changed(String channel, JsonNode rows, Instant received) {
            if (!current()) return;
            if (feed == null) {
                if ("orders".equals(channel)) rows.forEach(services.orders::apply);
                requested = true;
                return;
            }
            var delta = feed.receive(channel,rows,received);
            requested |= delta.changed() || delta.incomplete();
            if (delta.orders().isEmpty()) return;
            if (!workers.order(owner, () -> AuthUserContext.runAs(owner, () -> {
                try {
                    if (!bindingCurrent()) {
                        disconnect(this,"PRIVATE_WS_BINDING_CHANGED");
                        return;
                    }
                    for (var row : delta.orders()) {
                        if (!current()) return;
                        services.orders.apply(row);
                    }
                } catch (RuntimeException failure) {
                    failWork("PRIVATE_WS_ORDER_RECONCILIATION_REQUIRED");
                }
            }))) failWork("PRIVATE_WS_ORDER_QUEUE_FULL");
        }

        private void failWork(String reason) {
            if (feed != null) feed.invalidate();
            disconnect(this,reason);
        }

        @Override public void bootstrap() {
            if (!current() || checking) return;
            checking = true;
            requested = false;
            long version = feed == null ? 0 : feed.version();
            Runnable job = () -> AuthUserContext.withBoundOkxAccount(owner, () -> {
                try {
                    if (!bindingCurrent()) {
                        disconnect(this,"PRIVATE_WS_BINDING_CHANGED");
                        return false;
                    }
                    var result = services.reconciliation.reconcile(owner);
                    synchronized (OkxPrivateSession.this) {
                        if (!current()) return false;
                        lastChecked = services.clock.instant();
                        checking = false;
                        if (feed != null) feed.reconciled(version,result.ready());
                        protocol.reconciled(result.ready());
                        if (result.ready()) attempt = 0;
                        if (readiness != null) readiness.updateConnection(result.ready() ? TradingEngineState.READY
                                : TradingEngineState.BLOCKED, result.ready() ? "PRIVATE_WS_RECONCILED"
                                : reconciliationReason(result.reason()));
                    }
                    return result.ready();
                } catch (RuntimeException failure) {
                    failWork("REST_RECONCILIATION_FAILED");
                    return false;
                }
            });
            if (workers == null) job.run();
            else if (!workers.reconcile(job)) failWork("PRIVATE_WS_RECONCILIATION_QUEUE_FULL");
        }
    }
}

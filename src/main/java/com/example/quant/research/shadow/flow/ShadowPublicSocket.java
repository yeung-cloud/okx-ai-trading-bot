package com.example.quant.research.shadow.flow;

import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dedicated public connection. The JDK listener only timestamps and hands off bounded text.
 * The single research worker owns connection state, validation and incremental windows.
 */
final class ShadowPublicSocket implements AutoCloseable {
    private static final int MAX_MESSAGE = 64 * 1024;
    private static final int MAX_PENDING_CHARS = 4 * 1024 * 1024;
    private static final int ACK_SECONDS = 12;
    private final ThreadPoolExecutor worker = ShadowFlowService.worker("shadow-flow-public", 2048);
    private final AtomicInteger queuedChars = new AtomicInteger();
    private final String venue;
    private final URI endpoint;
    private final ObjectReader reader;
    private final ObjectMapper json;
    private final Clock clock;
    private final Connector connector;
    private final FlowCatalog catalog;
    private final FlowHistory history;
    private final int pingSeconds;
    private final int timeoutSeconds;
    private volatile java.util.function.ObjLongConsumer<String> timing = (name,nanos) -> {};
    private volatile java.util.function.Consumer<String> counter = name -> {};
    private volatile boolean closed;
    private volatile Session session;
    private volatile Failure lastFailure;
    private Instant nextAttempt = Instant.EPOCH;
    private int failures;

    interface Connector {
        CompletableFuture<WebSocket> connect(URI uri, WebSocket.Listener listener);
    }

    static final class PublicConnector implements Connector {
        private static final Duration TIMEOUT = Duration.ofSeconds(6);
        private HttpClient client;

        @Override public CompletableFuture<WebSocket> connect(URI uri, WebSocket.Listener listener) {
            if (client == null) client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
            return client.newWebSocketBuilder().connectTimeout(TIMEOUT).buildAsync(uri, listener);
        }
    }

    private record Failure(Instant at, String reason) {}
    private record Topic(String instId, String channel) {}

    static URI endpoint(RealtimeProperties.Ws ws, TradingMode mode) {
        if (mode == TradingMode.DISABLED) return null;
        String location = mode.demo() ? ws.demoPublicUrl() : ws.publicUrl();
        String expected = mode.demo() ? "wspap.okx.com" : "ws.okx.com";
        if (location == null) return null;
        try {
            var uri = URI.create(location);
            return "wss".equalsIgnoreCase(uri.getScheme()) && expected.equalsIgnoreCase(uri.getHost())
                    && "/ws/v5/public".equals(uri.getRawPath()) && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443 || uri.getPort() == 8443) ? uri : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    ShadowPublicSocket(String venue, URI endpoint, RealtimeProperties.Ws ws, ObjectMapper json, Clock clock,
                       Connector connector, FlowCatalog catalog, FlowHistory history) {
        this.venue = venue;
        this.endpoint = endpoint;
        this.reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.json = json;
        this.clock = clock;
        this.connector = connector;
        this.catalog = catalog;
        this.history = history;
        timeoutSeconds = Math.min(30, ws.heartbeatTimeoutSeconds());
        pingSeconds = Math.min(ws.heartbeatIntervalSeconds(), timeoutSeconds - 5);
    }

    void monitor(com.example.quant.latency.ExecutionPulse metrics) {
        metrics.watch("flow_feed",worker);
        timing = metrics::measure;
        counter = metrics::count;
    }

    String failure(Instant at) {
        var active = session;
        Failure problem = active == null ? lastFailure : active.failure.get();
        return problem != null && !problem.at.isAfter(at) ? problem.reason : null;
    }

    void tick() {
        Instant now = clock.instant();
        try {
            worker.execute(() -> maintain(now));
        } catch (RejectedExecutionException full) {
            counter.accept("flow_overflow");
            var active = session;
            if (active != null) active.fail("TRUNCATED", now);
        }
    }

    private void maintain(Instant now) {
        if (closed) return;
        history.expire(now);
        var plan = catalog.plan();
        // A refresh can finish after this tick was queued. Never apply a future plan to the tick,
        // or tear down a healthy connection merely because the catalogue worker ran ahead.
        if (plan.effectiveAt() != null && now.isBefore(plan.effectiveAt())) return;
        var active = session;
        if (!plan.fresh(now) || plan.active().isEmpty()) {
            if (active != null) disconnect(active, new Failure(now, "STALE"), now);
            return;
        }
        if (active == null) {
            if (now.isBefore(nextAttempt)) return;
            var opening = new Session(now);
            session = opening;
            try {
                connector.connect(endpoint, opening).whenComplete((ws, e) -> {
                    if (e != null) opening.fail("CONNECT_FAILED", clock.instant());
                    else if (ws != null && (closed || session != opening)) ws.abort();
                });
            } catch (RuntimeException failure) {
                opening.fail("CONNECT_FAILED", clock.instant());
            }
            return;
        }

        try {
            if (active.failure.get() == null) active.pulse(now, plan.active());
        } catch (RuntimeException error) {
            active.fail("DISCONNECTED", now);
        }
        var failure = active.failure.get();
        if (failure != null) disconnect(active, failure, now);
    }

    private void disconnect(Session active, Failure failure, Instant now) {
        lastFailure = failure;
        session = null;
        for (String symbol : active.windows.keySet())
            history.publish(FlowSnapshot.unavailable(symbol, failure.at, venue, failure.reason));
        active.windows.clear();
        if (active.socket != null) active.socket.abort();
        int seconds = Math.min(120, 2 << Math.min(failures, 6));
        failures = Math.min(failures + 1, 6);
        nextAttempt = now.plusSeconds(seconds).plusMillis(ThreadLocalRandom.current().nextInt(1000));
    }

    @Override public void close() {
        closed = true;
        var active = session;
        session = null;
        worker.shutdownNow();
        if (active != null && active.socket != null) active.socket.abort();
    }

    private final class Session implements WebSocket.Listener {
        private final AtomicReference<Failure> failure = new AtomicReference<>();
        private final Map<String, FlowWindow> windows = new HashMap<>();
        private final Set<Topic> pending = new HashSet<>();
        private final Instant started;
        private volatile WebSocket socket;
        private StringBuilder fragments;
        private CompletableFuture<WebSocket> output;
        private Instant lastSeen, lastPing, ackDeadline, nextChange, sendingSince;

        Session(Instant started) {
            this.started = started;
        }

        private boolean valid() {
            return !closed && session == this && failure.get() == null;
        }

        private void fail(String reason, Instant at) {
            failure.compareAndSet(null, new Failure(at, reason));
        }

        private void enqueue(int chars, Runnable action, Instant received) {
            if (!valid()) return;
            if (queuedChars.addAndGet(chars) <= MAX_PENDING_CHARS) {
                long queued = System.nanoTime();
                try {
                    worker.execute(() -> {
                        try {
                            timing.accept("flow_queue_wait",System.nanoTime()-queued);
                            if (valid()) action.run();
                        } catch (RuntimeException unexpected) {
                            fail("INVALID", received);
                        } finally {
                            queuedChars.addAndGet(-chars);
                        }
                    });
                    return;
                } catch (RejectedExecutionException full) {
                    // Dropping even one print would bias CVD. Quarantine the entire generation.
                }
            }
            queuedChars.addAndGet(-chars);
            counter.accept("flow_overflow");
            fail("TRUNCATED", received);
        }

        @Override public void onOpen(WebSocket ws) {
            socket = ws;
            if (!valid()) {
                ws.abort();
                return;
            }
            Instant now = clock.instant();
            enqueue(0, () -> {
                output = CompletableFuture.completedFuture(ws);
                lastSeen = now;
                var plan = catalog.plan();
                if (plan.fresh(now)) reconcile(now, plan.active());
            }, now);
            ws.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            if (!valid()) return null;
            Instant now = clock.instant();
            if (part.length() > MAX_MESSAGE - (fragments == null ? 0 : fragments.length())) {
                fragments = null;
                fail("TRUNCATED", now);
                return null;
            }
            if (!last) {
                if (fragments == null) fragments = new StringBuilder();
                fragments.append(part);
            } else {
                String message = fragments == null ? part.toString() : fragments.append(part).toString();
                fragments = null;
                enqueue(message.length(), () -> receive(message, now), now);
            }
            if (valid()) ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            fail("INVALID", clock.instant());
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            fail("DISCONNECTED", clock.instant());
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) {
            fail("DISCONNECTED", clock.instant());
        }

        private void pulse(Instant now, Set<String> desired) {
            if (output == null) {
                if (!now.isBefore(started.plusSeconds(8))) fail("CONNECT_TIMEOUT", now);
                return;
            }
            if (!pending.isEmpty() && !now.isBefore(ackDeadline)) {
                fail("ACK_TIMEOUT", now);
                return;
            }
            if (!now.isBefore(lastSeen.plusSeconds(timeoutSeconds))
                    || !output.isDone() && !now.isBefore(sendingSince.plusSeconds(ACK_SECONDS))) {
                fail("HEARTBEAT_TIMEOUT", now);
                return;
            }
            if (!now.isBefore(lastSeen.plusSeconds(pingSeconds)) && (lastPing == null || lastPing.isBefore(lastSeen))) {
                send("ping", now);
                lastPing = now;
            }
            if (pending.isEmpty() && !now.isBefore(started.plusSeconds(90))) failures = 0;
            if (!windows.isEmpty()) {
                long began = System.nanoTime();
                try { for (FlowWindow window : windows.values()) window.advance(now); }
                finally { timing.accept("flow_publish",System.nanoTime()-began); }
            }
            reconcile(now, desired);
        }

        private void reconcile(Instant now, Set<String> desired) {
            if (!pending.isEmpty() || nextChange != null && now.isBefore(nextChange) || windows.keySet().equals(desired))
                return;
            var drop = new HashSet<>(windows.keySet());
            drop.removeAll(desired);
            var add = new HashSet<>(desired);
            add.removeAll(windows.keySet());
            for (String symbol : drop) {
                windows.remove(symbol);
                history.publish(FlowSnapshot.unavailable(symbol, now, venue, "NOT_SUBSCRIBED"));
            }
            for (String symbol : add) {
                history.publish(FlowSnapshot.unavailable(symbol, now, venue, "WARMING_UP"));
                windows.put(symbol, new FlowWindow(symbol, venue, now, history::publish));
            }
            // At most two commands per 20 s, normally two per minute. One socket, no authenticated topics.
            nextChange = now.plusSeconds(20);
            ackDeadline = now.plusSeconds(ACK_SECONDS);
            batch("unsubscribe", drop, now);
            batch("subscribe", add, now);
        }

        private void batch(String op, Set<String> symbols, Instant now) {
            if (symbols.isEmpty()) return;
            var topics = new ArrayList<Topic>();
            for (String symbol : symbols) {
                for (String channel : FlowFeed.CHANNELS) topics.add(new Topic(symbol, channel));
            }
            if ("subscribe".equals(op)) pending.addAll(topics);
            try {
                send(json.writeValueAsString(Map.of("op", op, "args", topics)), now);
            } catch (IOException invalid) {
                fail("INVALID", now);
            }
        }

        private void send(String text, Instant now) {
            if (output.isDone()) sendingSince = now;
            output = output.thenCompose(ws -> valid() ? ws.sendText(text, true)
                    : CompletableFuture.completedFuture(ws));
            output.whenComplete((ws, ex) -> {
                if (ex != null) fail("SEND_FAILED", clock.instant());
            });
        }

        private void receive(String message, Instant receipt) {
            lastSeen = receipt;
            if ("pong".equals(message)) return;
            JsonNode root;
            try {
                root = reader.readTree(message);
            } catch (IOException invalid) {
                fail("INVALID", receipt);
                return;
            }
            String event = root.path("event").asText();
            if ("error".equals(event) || "notice".equals(event)) {
                fail("error".equals(event) ? "SUBSCRIPTION_FAILED" : "DISCONNECTED", receipt);
                return;
            }
            if ("unsubscribe".equals(event)) return;
            var arg = root.path("arg");
            String symbol = arg.path("instId").asText();
            String channel = arg.path("channel").asText();
            if (symbol.isEmpty() || !FlowFeed.CHANNELS.contains(channel)) {
                fail("INVALID", receipt);
                return;
            }
            var window = windows.get(symbol);
            if (window == null) return; // A final message from an instrument being rotated out.
            pending.remove(new Topic(symbol, channel));
            if ("subscribe".equals(event)) return;
            JsonNode data = root.path("data");
            if (!event.isEmpty() || !data.isArray() || data.isEmpty()) {
                window.fault(channel, "INVALID", receipt);
            } else if (data.size() > 512) {
                window.fault(channel, "TRUNCATED", receipt);
            } else {
                long began = System.nanoTime();
                try { for (var row : data) FlowFeed.push(window, symbol, channel, row, receipt); }
                finally { timing.accept("flow_update",System.nanoTime()-began); }
            }
        }
    }
}

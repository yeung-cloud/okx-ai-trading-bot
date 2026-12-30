package com.example.quant.crypto;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.OkxProperties;
import com.example.quant.okxtrade.OkxApiRejectedException;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class OkxRestClient {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.quant.latency.ExecutionPulse pulse;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);

    private final OkxProperties okxProperties;
    private final OkxAccountBindingService bindingService;
    private final OkxSigner signer;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private TradingMode tradingMode = TradingMode.DISABLED;
    private OkxRestResilience resilience;
    private final OkxQuotaIdentity quotaIdentity = new OkxQuotaIdentity();
    private volatile long okxTimeOffsetMillis;
    private volatile long okxTimeOffsetExpiresAtMillis;
    private volatile long lastSignatureAt;
    private volatile boolean clockVerified;
    private volatile ExchangeClock marketClock;
    record TimeRange(Instant earliest, Instant latest) {}
    private record ExchangeClock(long server, long received, long receivedNanos, long roundTrip) {}

    /** Passive bounds for deciding whether a closed-bar cache is still in the same exchange period. */
    TimeRange marketTimeWindow() {
        var sample = marketClock;
        if (!clockVerified || sample == null || !publicMarketAllowed()) return null;
        long age = System.nanoTime() - sample.receivedNanos();
        if (age < 0 || age >= TimeUnit.SECONDS.toNanos(60)) return null;
        long ms = TimeUnit.NANOSECONDS.toMillis(age);
        if (Math.abs(System.currentTimeMillis() - sample.received() - ms) > 10) return null;
        Instant earliest = Instant.ofEpochMilli(sample.server()).plusMillis(ms);
        // Include the entire measured round trip plus a guard for timestamp granularity and drift.
        return new TimeRange(earliest.minusMillis(25), earliest.plusMillis(sample.roundTrip() + 25));
    }

    private static boolean publicMarketAllowed() {
        return !"DEMO".equalsIgnoreCase(System.getProperty("MARKET_DATA_MODE",
                System.getenv().getOrDefault("MARKET_DATA_MODE", "PUBLIC")));
    }
    private final AtomicReference<CompletableFuture<Long>> clockRead = new AtomicReference<>();
    private final ThreadPoolExecutor clockWorker = new ThreadPoolExecutor(0, 1, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                var thread = new Thread(null, work, "okx-public-clock", 0, false);
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    public OkxRestClient(OkxProperties okxProperties, OkxAccountBindingService bindingService,
                         OkxSigner signer, ObjectMapper objectMapper) {
        this(okxProperties, bindingService, signer, objectMapper,
                buildHttpClient(),
                TradingMode.DISABLED);
    }

    private static HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT);
        ProxySelector proxySelector = resolveEnvProxySelector();
        if (proxySelector != null) {
            builder.proxy(proxySelector);
        }
        return builder.build();
    }

    private static ProxySelector resolveEnvProxySelector() {
        String raw = firstNonBlank(
                System.getenv("OKX_HTTP_PROXY"),
                System.getenv("HTTPS_PROXY"),
                System.getenv("https_proxy"),
                System.getenv("HTTP_PROXY"),
                System.getenv("http_proxy")
        );
        if (raw == null) {
            return null;
        }
        try {
            String normalized = raw.contains("://") ? raw : "http://" + raw;
            URI uri = URI.create(normalized);
            if (uri.getHost() != null && uri.getPort() > 0) {
                return ProxySelector.of(new InetSocketAddress(uri.getHost(), uri.getPort()));
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to default system proxy selector.
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return null;
    }

    @Autowired
    void configureTradingMode(TradingProperties tradingProperties) {
        this.tradingMode = tradingProperties == null ? TradingMode.DISABLED : tradingProperties.mode();
    }

    @Autowired(required = false)
    void configureResilience(OkxRestResilience resilience) {
        this.resilience = resilience;
    }

    OkxRestClient(OkxProperties okxProperties, OkxAccountBindingService bindingService,
                  OkxSigner signer, ObjectMapper objectMapper, HttpClient httpClient) {
        this(okxProperties, bindingService, signer, objectMapper, httpClient, TradingMode.LIVE);
    }

    OkxRestClient(OkxProperties okxProperties, OkxAccountBindingService bindingService,
                  OkxSigner signer, ObjectMapper objectMapper, HttpClient httpClient, TradingMode tradingMode) {
        this.okxProperties = okxProperties;
        this.bindingService = bindingService;
        this.signer = signer;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.tradingMode = tradingMode == null ? TradingMode.DISABLED : tradingMode;
    }

    public String status() {
        return "okx-rest-client-ready";
    }

    public TradingMode tradingMode() { return tradingMode; }

    public boolean hasCredentials() {
        return credentials().isPresent();
    }

    /**
     * 仅供测试用 no-arg 构造器：所有字段为 null，生产代码不应调用。
     * 测试通过子类化并 override {@link #publicGet(String)} 来注入测试数据。
     */
    protected OkxRestClient() {
        this.okxProperties = null;
        this.bindingService = null;
        this.signer = null;
        this.objectMapper = null;
        this.httpClient = null;
        this.tradingMode = TradingMode.DISABLED;
    }

    public JsonNode publicGet(String requestPath) {
        return publicGet(requestPath, REQUEST_TIMEOUT);
    }

    public JsonNode publicGet(String requestPath, Duration timeout) {
        if (httpClient == null || okxProperties == null) {
            return publicGetWithoutHttpClient(requestPath);
        }
        if (!publicMarketAllowed()) {
            throw new IllegalStateException("MARKET_DATA_MODE=DEMO is unavailable for OKX public REST market data; refusing silent PUBLIC fallback");
        }
        Duration effectiveTimeout = timeout == null || timeout.isZero() || timeout.isNegative()
                ? REQUEST_TIMEOUT
                : timeout;
        return send(requestBuilder(requestPath, effectiveTimeout).GET().build());
    }

    protected JsonNode publicGetWithoutHttpClient(String requestPath) {
        throw new IllegalStateException("OKX REST client unavailable for path: " + requestPath);
    }

    public JsonNode privateGet(String requestPath) {
        OkxAccountBindingService.OkxCredentials credentials = credentials()
                .orElseThrow(() -> new IllegalStateException("OKX account is not bound"));
        return signedGet(requestPath, credentials);
    }

    /** Read using only the current user's binding. Never fall back to system credentials. */
    public JsonNode privateGetForBoundAccount(String requestPath) {
        AuthUserContext.currentUsername().orElseThrow(() -> new IllegalStateException("OKX account owner is required"));
        AuthUserContext.requiresBoundOkxAccount(); // Validate any enclosing strict owner before looking up a binding.
        return signedGet(requestPath, bindingService.readOnlyCredentials()
                .orElseThrow(() -> new IllegalStateException("OKX account is not bound")));
    }

    private JsonNode signedGet(String requestPath, OkxAccountBindingService.OkxCredentials credentials) {
        String timestamp = okxTimestamp();
        String signature = signer.sign(timestamp, "GET", requestPath, "", credentials.secret());
        HttpRequest.Builder builder = requestBuilder(requestPath)
                .GET()
                .header("OK-ACCESS-KEY", credentials.apiKey())
                .header("OK-ACCESS-SIGN", signature)
                .header("OK-ACCESS-TIMESTAMP", timestamp)
                .header("OK-ACCESS-PASSPHRASE", credentials.passphrase());
        applyTradingMode(builder);
        var result = send(builder.build());
        if ("/api/v5/account/config".equals(requestPath))
            quotaIdentity.observe(tradingMode,credentials.apiKey(),result);
        return result;
    }

    public JsonNode privatePost(String requestPath, Map<String, String> payload) {
        return privatePost(requestPath, payload, null);
    }

    public JsonNode privatePost(String requestPath, Object payload) {
        return privatePost(requestPath, payload, null);
    }

    public JsonNode privatePost(String requestPath, Object payload, Runnable beforeSend) {
        OkxAccountBindingService.OkxCredentials credentials;
        try {
            credentials = credentials().orElseThrow(() -> new IllegalStateException("OKX account is not bound"));
        } catch (RuntimeException unavailable) {
            throw new OrderNotSubmittedException("OKX account credentials unavailable before submission", unavailable);
        }
        try {
            String body = objectMapper.writeValueAsString(payload);
            String timestamp = okxTimestamp();
            String signature = signer.sign(timestamp, "POST", requestPath, body, credentials.secret());
            HttpRequest.Builder builder = requestBuilder(requestPath)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("OK-ACCESS-KEY", credentials.apiKey())
                    .header("OK-ACCESS-SIGN", signature)
                    .header("OK-ACCESS-TIMESTAMP", timestamp)
                    .header("OK-ACCESS-PASSPHRASE", credentials.passphrase());
            applyTradingMode(builder);
            // Take identity from the exact immutable body being signed, not a mutable caller map.
            var singleOrder = "/api/v5/trade/order".equals(requestPath) ? objectMapper.readTree(body) : null;
            boolean increase = singleOrder != null && !singleOrder.path("reduceOnly").asBoolean(false)
                    || "/api/v5/account/set-leverage".equals(requestPath);
            Runnable check = increase ? currentBindingCheck(credentials, beforeSend) : beforeSend;
            return send(builder.build(), check, singleOrder);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("OKX request failed: " + ex.getMessage(), ex);
        }
    }

    /** The owner lock pins the binding. Revalidate time-sensitive entry facts after the last credential read. */
    @FunctionalInterface
    public interface FinalEntryCheck extends Runnable {}

    private Runnable currentBindingCheck(OkxAccountBindingService.OkxCredentials signed, Runnable check) {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        if (OkxCredentialStore.SYSTEM_USER.equals(owner) && !AuthUserContext.requiresBoundOkxAccount()) return check;
        return () -> {
            if (check != null && !(check instanceof FinalEntryCheck)) check.run();
            // A signed request can be queued behind an exchange limiter. Never send an entry for
            // a binding the operator has removed or replaced in the meantime.
            try {
                if (AuthUserContext.currentUsername().filter(owner::equals).isEmpty()
                        || bindingService.readOnlyCredentials().filter(signed::equals).isEmpty())
                    throw new OrderNotSubmittedException("ENTRY_BINDING_CHANGED", null);
            } catch (OrderNotSubmittedException rejected) {
                throw rejected;
            } catch (RuntimeException unavailable) {
                throw new OrderNotSubmittedException("ENTRY_BINDING_UNVERIFIED", unavailable);
            }
            if (check instanceof FinalEntryCheck) check.run();
        };
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Optional<OkxAccountBindingService.OkxCredentials> credentials() {
        // A personal account that was just unbound must never inherit the system's exchange keys.
        if (AuthUserContext.requiresBoundOkxAccount()
                || AuthUserContext.currentUsername().filter(owner -> !OkxCredentialStore.SYSTEM_USER.equals(owner)).isPresent())
            return bindingService.readOnlyCredentials();
        Optional<OkxAccountBindingService.OkxCredentials> bound = bindingService.credentials();
        if (bound.isPresent()) {
            return bound;
        }
        if (hasText(okxProperties.api().key()) && hasText(okxProperties.api().secret())
                && hasText(okxProperties.api().passphrase())) {
            return Optional.of(new OkxAccountBindingService.OkxCredentials(
                    okxProperties.api().key(),
                    okxProperties.api().secret(),
                    okxProperties.api().passphrase()
            ));
        }
        return Optional.empty();
    }

    private HttpRequest.Builder requestBuilder(String requestPath) {
        return requestBuilder(requestPath, REQUEST_TIMEOUT);
    }

    private HttpRequest.Builder requestBuilder(String requestPath, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(okxProperties.api().baseUrl() + requestPath))
                .header("User-Agent", "Mozilla/5.0 (compatible; QuantDesk/1.0)")
                .header("Accept", "application/json")
                .timeout(timeout == null || timeout.isZero() || timeout.isNegative() ? REQUEST_TIMEOUT : timeout);
    }

    private void applyTradingMode(HttpRequest.Builder builder) {
        if (tradingMode.demo()) {
            builder.header("x-simulated-trading", "1");
        }
    }

    private String okxTimestamp() {
        lastSignatureAt = System.currentTimeMillis();
        long offset = okxTimeOffsetMillis();
        // Cold reads can take more than one round trip. Sign after they finish.
        return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(System.currentTimeMillis() + offset));
    }

    private long okxTimeOffsetMillis() {
        while (System.currentTimeMillis() >= okxTimeOffsetExpiresAtMillis) {
            var active = clockRead.get();
            if (active != null) {
                long start = System.nanoTime();
                try { return active.join(); }
                finally { com.example.quant.latency.ExecutionSpan.stage("clock_wait", System.nanoTime() - start); }
            }
            var request = new CompletableFuture<Long>();
            if (clockRead.compareAndSet(null, request)) {
                updateClock(request, false);
                return request.join();
            }
        }
        return okxTimeOffsetMillis;
    }

    // Only refresh an already verified, recently used sender. Never cause network traffic at startup
    // or block the scheduling thread behind a public REST limiter.
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 5_000L)
    void refreshClock() {
        long now = System.currentTimeMillis();
        long remaining = okxTimeOffsetExpiresAtMillis - now;
        if (!clockVerified || remaining <= 0 || remaining > 15_000L || lastSignatureAt < now - 60_000L) return;
        var request = new CompletableFuture<Long>();
        if (!clockRead.compareAndSet(null, request)) return;
        try {
            clockWorker.execute(() -> updateClock(request, true));
        } catch (RejectedExecutionException unavailable) {
            request.completeExceptionally(unavailable);
            clockRead.compareAndSet(request, null);
        }
    }

    private void updateClock(CompletableFuture<Long> request, boolean proactive) {
        long start = System.currentTimeMillis();
        try {
            long remaining = okxTimeOffsetExpiresAtMillis - start;
            if (remaining > (proactive ? 15_000L : 0L)) return;
            long timingStart = System.nanoTime();
            JsonNode data = publicGet("/api/v5/public/time").path("data");
            long server = data.isArray() && data.size() == 1 ? data.get(0).path("ts").asLong(0L) : 0L;
            if (server <= 0) throw new IllegalStateException("INVALID_EXCHANGE_CLOCK");
            long received = System.currentTimeMillis();
            long receivedNanos = System.nanoTime();
            long elapsed = (receivedNanos - timingStart) / 1_000_000L;
            boolean consistent = Math.abs(received - start - elapsed) < 10;
            marketClock = consistent ? new ExchangeClock(server, received, receivedNanos, elapsed) : null;
            if (pulse != null && consistent) {
                pulse.clock(server - received + elapsed / 2, (elapsed + 1) / 2 + 1, Instant.ofEpochMilli(received));
            }
            okxTimeOffsetMillis = server - received;
            okxTimeOffsetExpiresAtMillis = received + 60_000L;
            clockVerified = true;
        } catch (RuntimeException unavailable) {
            // A failed early refresh cannot discard a currently valid offset or extend its lifetime.
            clockVerified = false;
            if (System.currentTimeMillis() >= okxTimeOffsetExpiresAtMillis) {
                okxTimeOffsetMillis = 0;
                okxTimeOffsetExpiresAtMillis = start + 10_000L;
            }
            if (pulse != null) pulse.count("clock_unavailable");
        } finally {
            request.complete(okxTimeOffsetMillis);
            clockRead.compareAndSet(request, null);
        }
    }

    @jakarta.annotation.PreDestroy
    void stopClock() {
        clockWorker.shutdown();
    }

    private JsonNode send(HttpRequest request) {
        return send(request, null, null);
    }

    private JsonNode send(HttpRequest request, Runnable beforeSend, JsonNode singleOrder) {
        OkxRestResilience activeResilience = this.resilience;
        if (activeResilience != null && request != null && request.uri() != null) {
            String path = request.uri().getPath();
            String method = request.method();
            var attempt = new java.util.function.Supplier<JsonNode>() {
                private long limitedAt;
                private boolean invoked;

                @Override public JsonNode get() {
                    invoked = true;
                    boolean retry = limitedAt != 0;
                    if (retry) com.example.quant.latency.ExecutionSpan.stage("rate_limit_wait",System.nanoTime()-limitedAt);
                    limitedAt = 0;
                    try { return sendOnce(request, beforeSend, singleOrder, retry); }
                    catch (OkxApiRejectedException.RateLimit rejected) {
                        limitedAt = System.nanoTime();
                        if (pulse != null) pulse.count("exchange_limited");
                        throw rejected;
                    }
                }
            };
            try {
                if (OkxRestResilience.scopedEndpoint(path,method)) {
                    String quota = quotaIdentity.quota(tradingMode,request.headers().firstValue("OK-ACCESS-KEY").orElse(null));
                    return activeResilience.executeForAccount(path,method,quota,attempt);
                }
                return activeResilience.execute(path,method,attempt);
            } catch (io.github.resilience4j.ratelimiter.RequestNotPermitted denied) {
                if ("POST".equals(method) && !attempt.invoked)
                    throw new OrderNotSubmittedException("LOCAL_RATE_LIMIT",denied);
                throw denied;
            } catch (io.github.resilience4j.circuitbreaker.CallNotPermittedException denied) {
                if ("POST".equals(method) && !attempt.invoked)
                    throw new OrderNotSubmittedException("LOCAL_CIRCUIT_OPEN",denied);
                throw denied;
            }
        }
        return sendOnce(request, beforeSend, singleOrder, false);
    }

    private JsonNode sendOnce(HttpRequest request, Runnable beforeSend, JsonNode singleOrder, boolean rateRetry) {
        // Run inside the limiter/retry supplier. A stale signal must never reach the transport.
        if ("GET".equals(request.method())) request = OkxEntryRead.restrict(request);
        if (beforeSend != null) beforeSend.run();
        if (singleOrder != null || "/api/v5/trade/close-position".equals(request.uri().getPath()))
            com.example.quant.latency.ExecutionSpan.submitted(rateRetry);
        try {
            long started = System.nanoTime();
            HttpResponse<String> response;
            try {
                response = httpClient.send(request,HttpResponse.BodyHandlers.ofString());
            } catch (java.net.http.HttpTimeoutException timeout) {
                if (pulse != null) pulse.count("api_timeout");
                throw timeout;
            } finally {
                long finished = System.nanoTime();
                com.example.quant.latency.ExecutionSpan.api(started, finished);
                if (pulse != null) pulse.measure("api_request", finished - started);
            }
            JsonNode root = null;
            String body = response.body();
            if (singleOrder != null) {
                if (body == null) {
                    throw new IllegalStateException("UNREADABLE_ORDER_RECEIPT HTTP " + response.statusCode());
                }
                try {
                    root = objectMapper.readTree(body);
                } catch (JsonProcessingException malformed) {
                    throw new IllegalStateException("UNREADABLE_ORDER_RECEIPT HTTP " + response.statusCode());
                }
                com.example.quant.okxtrade.OrderEvidence.requireConsistentIdentity(root,
                        singleOrder.path("clOrdId").asText(""), singleOrder.path("instId").asText(""));
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw httpFailure(response.statusCode(), body);
            }
            if (root == null) {
                if (body == null) throw new IllegalStateException("OKX empty response HTTP " + response.statusCode());
                root = objectMapper.readTree(body);
            }
            String code = root.path("code").asText("0");
            if (!"0".equals(code)) {
                throw OkxApiRejectedException.fromResponse(root, okxErrorDetail(root));
            }
            return root;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OKX request interrupted", ex);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("OKX request failed: " + describeException(ex), ex);
        }
    }

    private static String describeException(Throwable ex) {
        if (ex == null) {
            return "unknown error";
        }
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String type = root.getClass().getSimpleName();
        String msg = root.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = ex.getMessage();
        }
        return (msg == null || msg.isBlank()) ? type : (type + ": " + msg);
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private IllegalStateException httpFailure(int status, String body) {
        String prefix = "OKX HTTP " + status;
        if (body == null || body.isBlank()) return new IllegalStateException(prefix);
        try {
            JsonNode root = objectMapper.readTree(body);
            String message = prefix + ": " + okxErrorDetail(root);
            var failure = OkxApiRejectedException.fromResponse(root, message);
            if (failure instanceof OkxApiRejectedException.DuplicateClientOrderIdException
                    || status == 429 && failure instanceof OkxApiRejectedException.RateLimit) return failure;
            return new IllegalStateException(message);
        } catch (Exception ignored) {
            return new IllegalStateException(prefix + ": " + compact(body));
        }
    }

    private static String okxErrorDetail(JsonNode root) {
        String code = root.path("code").asText("");
        String msg = root.path("msg").asText("");
        List<String> details = new ArrayList<>();
        JsonNode data = root.path("data");
        if (data.isArray()) {
            for (JsonNode item : data) {
                String sCode = item.path("sCode").asText("");
                String sMsg = item.path("sMsg").asText("");
                if (hasText(sCode) || hasText(sMsg)) {
                    details.add("sCode=" + valueOrDash(sCode) + ", sMsg=" + valueOrDash(sMsg));
                }
            }
        }
        StringBuilder message = new StringBuilder("OKX");
        if (hasText(code)) {
            message.append(" code=").append(code);
        }
        if (hasText(msg)) {
            message.append(", msg=").append(msg);
        }
        if (!details.isEmpty()) {
            message.append(", details=[").append(String.join("; ", details)).append("]");
        }
        return message.toString();
    }

    private static String valueOrDash(String value) {
        return hasText(value) ? compact(value) : "-";
    }

    private static String compact(String body) {
        String compact = body.replaceAll("\\s+", " ").trim();
        return compact.substring(0, Math.min(300, compact.length()));
    }
}

package com.example.quant.crypto;

import com.example.quant.okxtrade.OkxApiRejectedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRateLimiterMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRetryMetrics;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * OKX REST 接口分组限流、429/50011 指数退避重试与熔断保护（基于 Resilience4j）。
 *
 * <p>分组限频依据 OKX V5 REST 官方文档（2 秒窗口，预留 ~10% 安全余量）：
 * <ul>
 *   <li>{@code MARKET_CANDLES} ({@code /api/v5/market/candles}, {@code history-candles}): 官方 20/2s -> 18/2s</li>
 *   <li>{@code MARKET_BOOKS} ({@code /api/v5/market/books}): 官方 20/2s -> 18/2s</li>
 *   <li>{@code MARKET_OTHER} ({@code /api/v5/market/*}): 官方 20/2s -> 18/2s</li>
 *   <li>{@code PUBLIC_DATA} ({@code /api/v5/public/*}, {@code /api/v5/support/*}): 官方 20/2s -> 18/2s</li>
 *   <li>{@code RUBIK_STAT} ({@code /api/v5/rubik/*}): 官方 10/2s -> 9/2s</li>
 *   <li>{@code ACCOUNT} 余额、持仓、最大数量、杠杆各 9/2s，账户配置 4/2s，其他合用 9/2s。</li>
 *   <li>{@code TRADE} 常规交易共 50/2s。保护和一键平仓按接口另限 20/2s，策略挂单列表独立 20/2s。</li>
 * </ul>
 *
 * <p>重试安全规则：
 * <ul>
 *   <li>GET 请求：对 HTTP 429、OKX 50011、HTTP 5xx 及瞬态 IO/超时做指数退避重试。</li>
 *   <li>POST 请求：<b>仅</b>对明确未执行即被限流拒绝的 HTTP 429 / OKX 50011 重试；
 *       对 5xx / IO / 超时<b>绝不</b>盲目重试，交由 {@code OkxTradeAdapter} 的 {@code clOrdId} 对账恢复。</li>
 * </ul>
 */
@Component
public class OkxRestResilience {
    private static final Logger log = LoggerFactory.getLogger(OkxRestResilience.class);

    public enum EndpointGroup {
        MARKET_CANDLES("okx-market-candles", 18, Duration.ofSeconds(2)),
        MARKET_BOOKS("okx-market-books", 18, Duration.ofSeconds(2)),
        MARKET_OTHER("okx-market-other", 18, Duration.ofSeconds(2)),
        PUBLIC_DATA("okx-public-data", 18, Duration.ofSeconds(2)),
        RUBIK_STAT("okx-rubik-stat", 9, Duration.ofSeconds(2)),
        ACCOUNT("okx-account", 9, Duration.ofSeconds(2)),
        TRADE("okx-trade", 50, Duration.ofSeconds(2));

        private final String id;
        private final int limitForPeriod;
        private final Duration refreshPeriod;

        EndpointGroup(String id, int limitForPeriod, Duration refreshPeriod) {
            this.id = id;
            this.limitForPeriod = limitForPeriod;
            this.refreshPeriod = refreshPeriod;
        }

        public String id() {
            return id;
        }

        public int limitForPeriod() {
            return limitForPeriod;
        }

        public Duration refreshPeriod() {
            return refreshPeriod;
        }
    }

    // OKX private limits are per endpoint and User ID. Unknown identities share every rolling
    // window. Never create a new budget for a query string, key alias, unknown path or retry.
    // The ACCOUNT circuit and request metrics still cover the whole group.
    private enum AccountEndpoint {
        BALANCE("balance",9), POSITIONS("positions",9), CONFIG("config",4),
        MAX_SIZE("max-size",9), SET_LEVERAGE("set-leverage",9);

        final String path;
        final int permits;
        AccountEndpoint(String resource,int permits) {
            this.path = "/api/v5/account/" + resource;
            this.permits = permits;
        }
        static AccountEndpoint match(String path) {
            int index = path.indexOf('?');
            String route = index < 0 ? path : path.substring(0,index);
            for (var endpoint : values()) if (endpoint.path.equals(route)) return endpoint;
            return null;
        }
    }

    private final OkxPermitQueue algoListReads;
    private final Map<AccountEndpoint, OkxPermitQueue> privateEndpoints = new EnumMap<>(AccountEndpoint.class);
    private final RateLimiterRegistry rateLimiterRegistry;
    private final RetryRegistry retryRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final MeterRegistry meterRegistry;
    private final Map<EndpointGroup, OkxPermitQueue> admissions = new EnumMap<>(EndpointGroup.class);
    private com.example.quant.latency.ExecutionPulse pulse;

    @Autowired(required = false)
    void monitor(com.example.quant.latency.ExecutionPulse pulse) {
        this.pulse = pulse;
        algoListReads.monitor(pulse,"rest_algo_list");
        privateEndpoints.forEach((endpoint,queue) -> queue.monitor(pulse,
                "rest_account_" + endpoint.name().toLowerCase(java.util.Locale.ROOT)));
        admissions.forEach((group,queue) -> queue.monitor(pulse,"rest_" + group.name().toLowerCase(java.util.Locale.ROOT)));
    }
    private final Map<EndpointGroup, CircuitBreaker> circuitBreakers = new EnumMap<>(EndpointGroup.class);
    private final Map<EndpointGroup, Retry> getRetries = new EnumMap<>(EndpointGroup.class);
    private final Map<EndpointGroup, Retry> postRetries = new EnumMap<>(EndpointGroup.class);

    @Autowired
    public OkxRestResilience(MeterRegistry meterRegistry) {
        this(meterRegistry, Duration.ofMillis(300), 3, Duration.ofSeconds(4));
    }

    public static OkxRestResilience defaultInstance() {
        return new OkxRestResilience(new SimpleMeterRegistry(), Duration.ofMillis(300), 3, Duration.ofSeconds(4));
    }

    OkxRestResilience(MeterRegistry meterRegistry, Duration initialBackoff, int maxAttempts, Duration rateLimitTimeout) {
        this.meterRegistry = meterRegistry == null ? new SimpleMeterRegistry() : meterRegistry;
        this.rateLimiterRegistry = RateLimiterRegistry.ofDefaults();
        this.retryRegistry = RetryRegistry.ofDefaults();
        this.circuitBreakerRegistry = CircuitBreakerRegistry.ofDefaults();

        IntervalFunction backoff = IntervalFunction.ofExponentialRandomBackoff(
                initialBackoff.toMillis(), 2.0, 0.25);

        for (EndpointGroup group : EndpointGroup.values()) {
            RateLimiterConfig rlConfig = RateLimiterConfig.custom()
                    .limitForPeriod(group.limitForPeriod())
                    .limitRefreshPeriod(group.refreshPeriod())
                    .timeoutDuration(rateLimitTimeout)
                    .build();
            admissions.put(group, new OkxPermitQueue(rateLimiterRegistry.rateLimiter(group.id(), rlConfig)));

            CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                    .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                    .slidingWindowSize(20)
                    .minimumNumberOfCalls(10)
                    .failureRateThreshold(50.0f)
                    .waitDurationInOpenState(Duration.ofSeconds(15))
                    .permittedNumberOfCallsInHalfOpenState(3)
                    .recordException(OkxRestResilience::countsAsCircuitFailure)
                    .build();
            circuitBreakers.put(group, circuitBreakerRegistry.circuitBreaker(group.id(), cbConfig));

            RetryConfig getRetryConfig = RetryConfig.custom()
                    .maxAttempts(Math.max(1, maxAttempts))
                    .intervalFunction(backoff)
                    .retryOnException(OkxRestResilience::isRetryableForGet)
                    .build();
            Retry getRetry = retryRegistry.retry(group.id() + "-get", getRetryConfig);
            getRetry.getEventPublisher().onRetry(event ->
                    log.warn("OKX REST retry group={} method=GET attempt={} reason={}",
                            group.id(), event.getNumberOfRetryAttempts(),
                            event.getLastThrowable() == null ? "-" : event.getLastThrowable().getMessage()));
            getRetries.put(group, getRetry);

            RetryConfig postRetryConfig = RetryConfig.custom()
                    .maxAttempts(Math.max(1, maxAttempts))
                    .intervalFunction(backoff)
                    // HTTP status and human-readable messages can contradict the actual order result.
                    .retryOnException(OkxApiRejectedException.RateLimit.class::isInstance)
                    .build();
            Retry postRetry = retryRegistry.retry(group.id() + "-post", postRetryConfig);
            postRetry.getEventPublisher().onRetry(event ->
                    log.warn("OKX REST rate-limit retry group={} method=POST attempt={} reason={}",
                            group.id(), event.getNumberOfRetryAttempts(),
                            event.getLastThrowable() == null ? "-" : event.getLastThrowable().getMessage()));
            postRetries.put(group, postRetry);
        }

        var algoConfig = RateLimiterConfig.custom()
                .limitForPeriod(20)
                .limitRefreshPeriod(EndpointGroup.TRADE.refreshPeriod())
                .timeoutDuration(rateLimitTimeout)
                .build();
        algoListReads = new OkxPermitQueue(rateLimiterRegistry.rateLimiter("okx-trade-algo-list", algoConfig),20,true);
        for (var endpoint : AccountEndpoint.values()) {
            var config = RateLimiterConfig.custom()
                    .limitForPeriod(endpoint.permits)
                    .limitRefreshPeriod(EndpointGroup.ACCOUNT.refreshPeriod())
                    .timeoutDuration(rateLimitTimeout)
                    .build();
            var name = "okx-account-" + endpoint.name().toLowerCase(java.util.Locale.ROOT);
            privateEndpoints.put(endpoint, new OkxPermitQueue(rateLimiterRegistry.rateLimiter(name,config),endpoint.permits,true));
        }
        TaggedRateLimiterMetrics.ofRateLimiterRegistry(rateLimiterRegistry).bindTo(this.meterRegistry);
        TaggedRetryMetrics.ofRetryRegistry(retryRegistry).bindTo(this.meterRegistry);
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakerRegistry).bindTo(this.meterRegistry);
    }

    static boolean scopedEndpoint(String path,String method) {
        return pendingAlgo(path,method) || (path != null && AccountEndpoint.match(path) != null);
    }

    static boolean pendingAlgo(String path,String method) {
        return "GET".equalsIgnoreCase(method) && path != null && (path.equals("/api/v5/trade/orders-algo-pending")
                || path.startsWith("/api/v5/trade/orders-algo-pending?"));
    }

    // Lower-volume trade resources retain the shared TRADE budget too. Only one algo is sent
    // per cancellation in OkxRestOrderGateway. Count across all instruments conservatively.
    private static String restrictedTradeRoute(String path, boolean post) {
        if (path == null) return null;
        int query = path.indexOf('?');
        String route = query < 0 ? path : path.substring(0, query);
        return switch (route) {
            case "/api/v5/trade/order-algo" -> post ? "PLACE_ALGO" : "ALGO_DETAIL";
            case "/api/v5/trade/cancel-algos", "/api/v5/trade/amend-algos",
                    "/api/v5/trade/close-position" -> route;
            default -> null;
        };
    }

    public boolean sparePublicReads(EndpointGroup group) {
        if (group != EndpointGroup.MARKET_CANDLES && group != EndpointGroup.PUBLIC_DATA
                && group != EndpointGroup.RUBIK_STAT) return false;
        return circuitBreakers.get(group).getState() == CircuitBreaker.State.CLOSED
                && admissions.get(group).idleCapacity();
    }

    public <T> T execute(String path, String method, Supplier<T> supplier) {
        return executeForAccount(path,method,"",supplier);
    }

    <T> T executeForAccount(String path,String method,String account,Supplier<T> supplier) {
        EndpointGroup group = classify(path);
        boolean isPost = "POST".equalsIgnoreCase(method);
        var endpoint = group == EndpointGroup.ACCOUNT ? AccountEndpoint.match(path.trim()) : null;
        boolean algoList = pendingAlgo(path,method);
        var admission = endpoint != null ? privateEndpoints.get(endpoint)
                : algoList ? algoListReads : admissions.get(group);
        String scope = endpoint != null || algoList ? java.util.Objects.toString(account,"")
                : group == EndpointGroup.TRADE ? restrictedTradeRoute(path,isPost) : null;
        CircuitBreaker circuitBreaker = circuitBreakers.get(group);
        Retry retry = isPost ? postRetries.get(group) : getRetries.get(group);

        Supplier<T> guarded = () -> {
            try {
                T result = supplier.get();
                incrementRequest(group, isPost ? "POST" : "GET", "success");
                return result;
            } catch (RuntimeException ex) {
                if (isHttp429(ex)) {
                    incrementRateLimitHit(group, "HTTP_429");
                } else if (isOkx50011(ex)) {
                    incrementRateLimitHit(group, "OKX_50011");
                }
                incrementRequest(group, isPost ? "POST" : "GET", "error");
                throw ex;
            }
        };

        Supplier<T> withRateLimiter = () -> {
            boolean limited = OkxEntryRead.limited(path,method);
            admission.acquire(OkxRequestPriority.urgent(path,isPost),pulse,scope,limited);
            try {
                return guarded.get();
            } catch (RuntimeException failure) {
                // Once the signal expired, no retry or backoff can revive this read.
                if (limited) OkxEntryRead.nanos();
                throw failure;
            }
        };
        Supplier<T> withCircuitBreaker = CircuitBreaker.decorateSupplier(circuitBreaker, withRateLimiter);
        Supplier<T> withRetry = Retry.decorateSupplier(retry, withCircuitBreaker);
        return withRetry.get();
    }

    public static EndpointGroup classify(String path) {
        if (path == null || path.isBlank()) {
            return EndpointGroup.PUBLIC_DATA;
        }
        String normalized = path.trim();
        if (normalized.startsWith("/api/v5/market/candles")
                || normalized.startsWith("/api/v5/market/history-candles")) {
            return EndpointGroup.MARKET_CANDLES;
        }
        if (normalized.startsWith("/api/v5/market/books")) {
            return EndpointGroup.MARKET_BOOKS;
        }
        if (normalized.startsWith("/api/v5/market/")) {
            return EndpointGroup.MARKET_OTHER;
        }
        if (normalized.startsWith("/api/v5/rubik/")) {
            return EndpointGroup.RUBIK_STAT;
        }
        if (normalized.startsWith("/api/v5/account/")) {
            return EndpointGroup.ACCOUNT;
        }
        if (normalized.startsWith("/api/v5/trade/")) {
            return EndpointGroup.TRADE;
        }
        return EndpointGroup.PUBLIC_DATA;
    }

    public MeterRegistry meterRegistry() {
        return meterRegistry;
    }

    public CircuitBreaker circuitBreaker(EndpointGroup group) {
        return circuitBreakers.get(group);
    }

    static boolean isRateLimitFailure(Throwable ex) {
        return isHttp429(ex) || isOkx50011(ex);
    }

    static boolean isRetryableForGet(Throwable ex) {
        if (isRateLimitFailure(ex)) {
            return true;
        }
        if (ex instanceof OkxApiRejectedException) {
            return false;
        }
        String message = ex == null ? "" : String.valueOf(ex.getMessage());
        if (message.startsWith("OKX HTTP 5")) {
            return true;
        }
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof HttpTimeoutException || cause instanceof IOException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static boolean countsAsCircuitFailure(Throwable ex) {
        if (ex instanceof OkxApiRejectedException && !isOkx50011(ex)) {
            // 业务拒绝（如 51008 余额不足、51016 重复 clOrdId）不是基础设施故障，不触发熔断
            return false;
        }
        if (isRateLimitFailure(ex)) {
            return true;
        }
        String message = ex == null ? "" : String.valueOf(ex.getMessage());
        if (message.startsWith("OKX HTTP 5")) {
            return true;
        }
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof HttpTimeoutException || cause instanceof IOException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static boolean isHttp429(Throwable ex) {
        if (ex == null || ex.getMessage() == null) {
            return false;
        }
        return ex.getMessage().startsWith("OKX HTTP 429");
    }

    private static boolean isOkx50011(Throwable ex) {
        if (ex == null) {
            return false;
        }
        return ex instanceof OkxApiRejectedException.RateLimit;
    }

    private void incrementRateLimitHit(EndpointGroup group, String code) {
        Counter.builder("okx.rest.rate_limit_hit")
                .tag("group", group.id())
                .tag("code", code)
                .register(meterRegistry)
                .increment();
    }

    private void incrementRequest(EndpointGroup group, String method, String outcome) {
        Counter.builder("okx.rest.requests")
                .tag("group", group.id())
                .tag("method", method)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }
}

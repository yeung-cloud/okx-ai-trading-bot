package com.example.quant.okxtrade;

import com.example.quant.crypto.OkxRestClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class OkxInstrumentRulesService implements OkxInstrumentRulesProvider, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OkxInstrumentRulesService.class);
    private static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);
    private static final String BULK_SWAP_PATH = "/api/v5/public/instruments?instType=SWAP";

    private final OkxRestClient okxRestClient;
    private final Duration cacheTtl;
    private final Supplier<Instant> clock;
    private final AtomicLong versions = new AtomicLong();
    private final AtomicReference<CompletableFuture<Catalog>> fetching = new AtomicReference<>();
    private final Map<String,CompletableFuture<Cached>> lookups = new ConcurrentHashMap<>();
    private final LinkedHashMap<String,Cached> singles = new LinkedHashMap<>();
    private volatile Catalog published;
    private volatile Instant lastUsed;
    private final ThreadPoolExecutor warmer = new ThreadPoolExecutor(0,1,60,TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(null,task,"okx-public-specs",0,false);
                thread.setDaemon(true);
                return thread;
            });

    // Public specifications have no private account data. Private state never enters this cache.
    record Metadata(String source, String exchange, String environment, String account,
                    Instant observedAt, Instant receivedAt, Instant updatedAt, Instant validUntil, long version) {
        boolean freshAt(Instant at) { return !at.isBefore(updatedAt) && at.isBefore(validUntil); }
    }
    private record Catalog(Map<String,OkxInstrumentRules> rules, Set<String> live, Metadata metadata) {}
    private record Cached(OkxInstrumentRules rules, Metadata metadata) {}

    @Autowired
    public OkxInstrumentRulesService(OkxRestClient okxRestClient) {
        this(okxRestClient, DEFAULT_CACHE_TTL);
    }

    OkxInstrumentRulesService(OkxRestClient okxRestClient, Duration cacheTtl) {
        this(okxRestClient,cacheTtl,Instant::now);
    }

    OkxInstrumentRulesService(OkxRestClient client, Duration ttl, Supplier<Instant> clock) {
        this.okxRestClient = client;
        this.cacheTtl = ttl;
        this.clock = clock;
    }

    private Metadata stamp(String source, Instant started, Instant received) {
        var updated = clock.get();
        if (updated.isBefore(received) || received.isBefore(started)
                || !cacheTtl.isZero() && !updated.isBefore(started.plus(cacheTtl))) {
            throw new IllegalStateException("INSTRUMENT_OBSERVATION_EXPIRED");
        }
        return new Metadata(source,"OKX", Objects.toString(okxRestClient.tradingMode(),"UNKNOWN"), "PUBLIC",
                started,received,updated,started.plus(cacheTtl),versions.incrementAndGet());
    }

    Metadata metadata(String symbol) {
        Catalog seen = published;
        if (seen != null && seen.rules().containsKey(symbol)) return seen.metadata();
        synchronized (singles) {
            Cached item = singles.get(symbol);
            return item == null ? null : item.metadata();
        }
    }

    @Override
    public OkxInstrumentRules cachedRules(String instId) {
        Catalog current = published;
        return current != null && current.metadata().freshAt(clock.get()) ? current.rules().get(instId) : null;
    }

    @Override
    public OkxInstrumentRules rules(String instId) {
        if (instId == null || instId.isBlank()) throw new IllegalArgumentException("OKX合约不能为空");
        Catalog catalog = bulk(null);
        if (catalog != null && catalog.rules().containsKey(instId)) return catalog.rules().get(instId);

        var request = new CompletableFuture<Cached>();
        var other = lookups.putIfAbsent(instId,request);
        if (other != null) {
            Cached item = other.join();
            if (!cacheTtl.isZero() && !item.metadata().freshAt(clock.get())) throw new IllegalStateException("INSTRUMENT_OBSERVATION_EXPIRED");
            return item.rules();
        }
        try {
            Instant start = clock.get();
            Cached item;
            synchronized (singles) { item = singles.get(instId); }
            if (item == null || !item.metadata().freshAt(start)) {
                item = fetchRules(instId,start);
                synchronized (singles) {
                    singles.put(instId,item);
                    if (singles.size() > 1024) singles.remove(singles.keySet().iterator().next());
                }
            }
            request.complete(item);
            return item.rules();
        } catch (RuntimeException | Error failure) {
            request.completeExceptionally(failure);
            throw failure;
        } finally { lookups.remove(instId,request); }
    }

    public Set<String> liveCryptoUsdtSwapIds(Duration timeout) {
        Catalog snapshot = bulk(timeout);
        if (snapshot == null || snapshot.live().isEmpty())
            throw new IllegalStateException("OKX live crypto USDT swap metadata unavailable");
        return snapshot.live();
    }

    /** Reading the research universe never owns a trading request or warms trading state. */
    public Set<String> observedCryptoUsdtSwapIds(Duration timeout) {
        Catalog snapshot = published;
        if (snapshot != null && snapshot.metadata().freshAt(clock.get()) && !snapshot.live().isEmpty())
            return snapshot.live();
        Set<String> observed = new HashSet<>();
        for (var item : instruments(okxRestClient.publicGet(BULK_SWAP_PATH,timeout))) {
            var rules = parseInstrumentRules(item);
            if (rules != null && isLiveCryptoSwap(item, rules)) observed.add(rules.instId());
        }
        return Set.copyOf(observed);
    }

    private static boolean isLiveCryptoSwap(JsonNode instrument, OkxInstrumentRules rules) {
        return rules.instId().endsWith("-USDT-SWAP") && "1".equals(instrument.path("instCategory").asText())
                && "live".equals(instrument.path("state").asText());
    }

    private static JsonNode instruments(JsonNode root) {
        if (root == null || !"0".equals(root.path("code").asText()) || !root.path("data").isArray())
            throw new IllegalStateException("INSTRUMENT_RESPONSE_INVALID");
        return root.path("data");
    }

    private Catalog bulk(Duration timeout) {
        Instant now = clock.get();
        lastUsed = now;
        Catalog seen = published;
        if (seen != null && seen.metadata().freshAt(now)) return seen;
        var request = new CompletableFuture<Catalog>();
        var other = fetching.compareAndExchange(null,request);
        if (other == null) {
            update(request,timeout,false);
            return request.join();
        }
        try {
            var result = timeout == null ? other.get() : other.get(timeout.toNanos(),TimeUnit.NANOSECONDS);
            return result != null && result.metadata().freshAt(clock.get()) ? result : null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("INSTRUMENT_REFRESH_INTERRUPTED",ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("INSTRUMENT_REFRESH_UNAVAILABLE",ex);
        }
    }

    // Never initiate downloads on application startup or for an idle terminal. A proactive
    // failure keeps only the original lifetime. Critical readers never wait on a fresh snapshot.
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30_000L,initialDelay = 30_000L)
    void refreshRules() {
        var snapshot = published;
        var used = lastUsed;
        var now = clock.get();
        if (snapshot == null || used == null || used.isBefore(now.minusSeconds(120))
                || !snapshot.metadata().freshAt(now) || snapshot.metadata().validUntil().isAfter(now.plusSeconds(120))) return;
        var request = new CompletableFuture<Catalog>();
        if (!fetching.compareAndSet(null,request)) return;
        try { warmer.execute(() -> update(request,null,true)); }
        catch (RejectedExecutionException busy) {
            request.complete(null);
            fetching.compareAndSet(request,null);
        }
    }

    private void update(CompletableFuture<Catalog> request, Duration timeout, boolean early) {
        try {
            var started = clock.get();
            var previous = published;
            if (previous != null && previous.metadata().freshAt(started)
                    && (!early || previous.metadata().validUntil().isAfter(started.plusSeconds(120)))) {
                request.complete(previous);
                return;
            }
            var root = timeout == null ? okxRestClient.publicGet(BULK_SWAP_PATH)
                    : okxRestClient.publicGet(BULK_SWAP_PATH,timeout);
            var received = clock.get();
            var rules = new HashMap<String,OkxInstrumentRules>();
            Set<String> live = new HashSet<>();
            for (JsonNode instrument : instruments(root)) {
                var contract = parseInstrumentRules(instrument);
                if (contract == null) continue;
                if (rules.putIfAbsent(contract.instId(),contract) != null)
                    throw new IllegalStateException("DUPLICATE_INSTRUMENT");
                if (isLiveCryptoSwap(instrument,contract)) live.add(contract.instId());
            }
            if (rules.isEmpty()) throw new IllegalStateException("INSTRUMENT_CATALOG_EMPTY");
            Catalog loaded = new Catalog(Map.copyOf(rules),Set.copyOf(live),stamp("OKX_SWAP_LIST",started,received));
            published = loaded;
            request.complete(loaded);
        } catch (RuntimeException unavailable) {
            log.warn("OKX SWAP rule refresh failed, retaining only unexpired evidence type={}",
                    unavailable.getClass().getSimpleName());
            request.complete(null);
        } finally {
            request.complete(null);
            fetching.compareAndSet(request,null);
        }
    }

    @Override @jakarta.annotation.PreDestroy
    public void close() { warmer.shutdownNow(); }

    private Cached fetchRules(String instId,Instant started) {
        try {
            JsonNode root = okxRestClient.publicGet("/api/v5/public/instruments?instType=SWAP&instId="
                    + OkxRestClient.encode(instId));
            Instant received = clock.get();
            JsonNode data = instruments(root);
            if (data.size() == 1) {
                OkxInstrumentRules rules = parseInstrumentRules(data.get(0));
                if (rules == null) {
                    throw new IllegalStateException("OKX合约规则字段无效：" + instId);
                }
                if (!instId.equalsIgnoreCase(rules.instId())) {
                    throw new IllegalStateException("OKX返回的合约不匹配：expected=" + instId
                            + ", actual=" + rules.instId());
                }
                log.info("Loaded OKX instrument rules instId={} ctVal={} ctValCcy={} lotSz={} minSz={} tickSz={}",
                        instId, rules.contractValue(), rules.contractValueCurrency(), rules.lotSize(),
                        rules.minSize(), rules.tickSize());
                return new Cached(rules,stamp("OKX_SINGLE_SWAP",started,received));
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("无法加载OKX合约规则，禁止下单：" + instId + "；" + ex.getMessage(), ex);
        }
        throw new IllegalStateException("无法加载OKX合约规则，禁止下单：" + instId + "，OKX返回空规则");
    }

    private static OkxInstrumentRules parseInstrumentRules(JsonNode instrument) {
        if (instrument == null || instrument.isMissingNode()) {
            return null;
        }
        String responseInstId = instrument.path("instId").asText("");
        String instType = instrument.path("instType").asText("");
        if (responseInstId.isBlank() || !"SWAP".equalsIgnoreCase(instType)) {
            return null;
        }
        BigDecimal contractValue = decimal(instrument, "ctVal");
        String contractValueCurrency = instrument.path("ctValCcy").asText("");
        BigDecimal lotSize = decimal(instrument, "lotSz");
        BigDecimal minSize = decimal(instrument, "minSz");
        BigDecimal tickSize = decimal(instrument, "tickSz");
        int maxLeverage = parseMaxLeverage(instrument.path("lever").asText("0"));
        BigDecimal maxMarketSize = decimal(instrument, "maxMktSz");
        if (contractValue.signum() <= 0 || contractValueCurrency.isBlank()
                || lotSize.signum() <= 0 || minSize.signum() <= 0 || tickSize.signum() <= 0) {
            return null;
        }
        return new OkxInstrumentRules(
                responseInstId,
                contractValue,
                contractValueCurrency,
                lotSize,
                minSize,
                tickSize,
                maxLeverage,
                maxMarketSize
        );
    }

    private static int parseMaxLeverage(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            int parsed = new BigDecimal(raw.trim()).intValue();
            return Math.max(0, parsed);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        String value = node.path(field).asText("0");
        if (value == null || value.isBlank()) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(value);
    }

}

package com.example.quant.realtime.ws;

import com.example.quant.agent.platform.AgentSymbolBindingService;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.live.TradingFeedHealth;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.event.MarketEventListener;
import com.example.quant.realtime.event.MarketEventSource;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.replay.MarketCandle1mEntity;
import com.example.quant.replay.MarketCandle1mService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * P4 OKX 实时行情双端点 WebSocket 客户端（独立于现有 Private WS）：
 * <ul>
 *   <li>Public 端点（{@code /ws/v5/public}）：订阅已绑定币种的 {@code tickers}、{@code books5}、{@code trades}</li>
 *   <li>Business 端点（{@code /ws/v5/business}）：订阅已绑定币种的 {@code candle1m}（OKX V5 官方已迁移至 business 端点，且省略已弃用的 8443 端口）</li>
 *   <li>支持运行期动态增减订阅、心跳检测、指数退避+抖动重连、重连后自动 REST 补齐 1m K 线</li>
 *   <li>热路径仅更新 {@link InMemoryMarketStateStore} 并派发内存事件；已收盘 1m K 线异步批量落库</li>
 * </ul>
 */
@Service
public class OkxRealtimeMarketWebSocketClient implements MarketEventSource, AgentSymbolBindingService.BindingChangeListener {
    private static final Logger log = LoggerFactory.getLogger(OkxRealtimeMarketWebSocketClient.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(6);
    private static WsConnector connector() {
        var http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        return (uri,listener) -> http.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT).buildAsync(uri,listener);
    }

    @FunctionalInterface
    public interface WsConnector {
        CompletableFuture<WebSocket> connect(URI uri, WebSocket.Listener listener);
    }

    private final RealtimeProperties properties;
    private final TradingProperties tradingProperties;
    private final InMemoryMarketStateStore stateStore;
    private final MarketCandle1mService candle1mService;
    private final ObjectMapper objectMapper;
    private final WsConnector connector;
    private final Clock clock;

    private final Map<String, List<MarketEventListener>> listenersBySymbol = new ConcurrentHashMap<>();
    private final Set<String> desiredSymbols = ConcurrentHashMap.newKeySet();
    private volatile Set<String> boundSymbols = Set.of();
    private final ArrayBlockingQueue<MarketCandle1mEntity> pendingCandleFlush = new ArrayBlockingQueue<>(4096);
    private final ThreadPoolExecutor asyncIoPool = new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128),r -> {
        Thread t = new Thread(r, "okx-ws-async-io");
        t.setDaemon(true);
        return t;
    });

    private final EndpointSession publicSession;
    private final EndpointSession businessSession;
    // The public scout feed cannot dispatch trading callbacks, warm a trading price, or backfill positions.
    public static final int SCOUT_BAR_LIMIT = 64;
    private final EndpointSession barSession = new EndpointSession("scout-bars", List.of("candle1m"));
    private volatile Set<String> barSymbols = Set.of();
    private Instant nextScoutConnection = Instant.EPOCH;
    private final java.util.concurrent.atomic.AtomicBoolean flushing = new java.util.concurrent.atomic.AtomicBoolean();
    private final EndpointSession scoutSession = new EndpointSession("scout", List.of("trades"));
    private final InMemoryMarketStateStore scoutTape = new InMemoryMarketStateStore();
    private volatile Set<String> scoutSymbols = Set.of();
    private volatile AgentSymbolBindingService bindingService;

    private final Timer messageLatencyTimer;
    private final Counter disconnectCounter;
    private final Counter droppedCounter;
    private final Counter backfillCounter;
    private volatile boolean started;
    private volatile TradingFeedHealth health;
    private volatile ExecutionPulse pulse;

    @Autowired
    void configureTrading(ExecutionPulse pulse, OkxMarketService market) {
        this.pulse = pulse;
        pulse.watch("market_io",asyncIoPool);
        this.health = new TradingFeedHealth(pulse,clock,stateStore,market,bar -> enqueueConfirmedCandle(bar,"REST_BACKFILL"));
    }

    @Autowired
    public OkxRealtimeMarketWebSocketClient(
            RealtimeProperties properties,
            TradingProperties tradingProperties,
            InMemoryMarketStateStore stateStore,
            @Autowired(required = false) MarketCandle1mService candle1mService,
            @Autowired(required = false) AgentSymbolBindingService bindingService,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this(properties, tradingProperties, stateStore, candle1mService, objectMapper, meterRegistry,
                connector(),
                Clock.systemUTC());
        if (bindingService != null) {
            this.bindingService = bindingService;
            bindingService.addBindingChangeListener(this);
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void syncOnStartup() {
        AgentSymbolBindingService svc = this.bindingService;
        if (svc != null && properties.ws().enabled()) {
            try {
                Set<String> active = svc.activeBoundSymbols();
                if (!active.isEmpty()) {
                    onBindingsChanged(active);
                }
            } catch (Exception ex) {
                log.warn("OkxRealtimeMarketWebSocketClient startup sync failed: {}", ex.getMessage());
            }
        }
    }

    OkxRealtimeMarketWebSocketClient(
            RealtimeProperties properties,
            TradingProperties tradingProperties,
            InMemoryMarketStateStore stateStore,
            MarketCandle1mService candle1mService,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            WsConnector connector,
            Clock clock
    ) {
        this.properties = properties == null ? new RealtimeProperties() : properties;
        this.tradingProperties = tradingProperties;
        this.stateStore = stateStore;
        this.candle1mService = candle1mService;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.connector = connector;
        this.clock = clock == null ? Clock.systemUTC() : clock;

        this.publicSession = new EndpointSession("public", List.of("tickers", "books5", "trades", "mark-price"));
        this.businessSession = new EndpointSession("business", List.of("candle1m"));

        this.messageLatencyTimer = Timer.builder("quant.ws.message.latency")
                .description("OKX WS message latency from exchange timestamp to local receive")
                .publishPercentileHistogram()
                .register(meterRegistry);
        this.disconnectCounter = Counter.builder("quant.ws.disconnects")
                .description("OKX realtime WS disconnect count")
                .register(meterRegistry);
        this.droppedCounter = Counter.builder("quant.ws.messages.dropped")
                .description("Dropped malformed or out-of-order WS messages")
                .register(meterRegistry);
        this.backfillCounter = Counter.builder("quant.ws.reconnect.backfills")
                .description("REST 1m candle backfills triggered after WS reconnect")
                .register(meterRegistry);
        Gauge.builder("quant.ws.subscriptions", desiredSymbols, Set::size)
                .description("Active subscribed symbols on realtime WS")
                .register(meterRegistry);
    }

    @Override
    public synchronized void subscribe(String symbol, MarketEventListener listener) {
        if (symbol == null || symbol.isBlank() || listener == null) {
            return;
        }
        String key = symbol.trim().toUpperCase(Locale.ROOT);
        listenersBySymbol.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(listener);
        if (desiredSymbols.add(key)) {
            syncSubscriptions();
        }
    }

    @Override
    public synchronized void unsubscribe(String symbol, MarketEventListener listener) {
        if (symbol == null || symbol.isBlank() || listener == null) {
            return;
        }
        String key = symbol.trim().toUpperCase(Locale.ROOT);
        List<MarketEventListener> list = listenersBySymbol.get(key);
        if (list != null) {
            list.remove(listener);
            if (list.isEmpty()) {
                listenersBySymbol.remove(key);
                if (!boundSymbols.contains(key) && desiredSymbols.remove(key)) {
                    syncSubscriptions();
                }
            }
        }
    }

    @Override
    public synchronized void onBindingsChanged(Set<String> activeSymbols) {
        Set<String> target = new HashSet<>();
        if (activeSymbols != null) {
            activeSymbols.forEach(s -> {
                if (s != null && !s.isBlank()) {
                    target.add(s.trim().toUpperCase(Locale.ROOT));
                }
            });
        }
        boundSymbols = Set.copyOf(target);
        target.addAll(listenersBySymbol.keySet());
        desiredSymbols.retainAll(target);
        desiredSymbols.addAll(target);
        syncSubscriptions();
    }

    public synchronized void setScoutCandleSymbols(Set<String> symbols) {
        if (symbols.size() > SCOUT_BAR_LIMIT) throw new IllegalArgumentException("scout candle limit");
        barSymbols = candle1mService == null ? Set.of() : Set.copyOf(symbols);
        if (barSymbols.isEmpty()) barSession.close();
        else barSession.syncSymbols(barSymbols);
    }

    public synchronized void setScoutSymbols(Set<String> symbols) {
        if (symbols.size() > 12) throw new IllegalArgumentException("scout subscription limit");
        Set<String> old = scoutSymbols;
        scoutSymbols = Set.copyOf(symbols);
        old.stream().filter(s -> !symbols.contains(s)).forEach(scoutTape::clear);
        if (symbols.isEmpty()) scoutSession.close();
        else scoutSession.syncSymbols(scoutSymbols);
    }

    public InMemoryMarketStateStore.Flow scoutFlow(String symbol, Instant asOf) {
        // Public evidence cannot reveal private subscriptions through symbol coverage.
        return scoutSymbols.contains(symbol) ? scoutTape.flowSnapshot(symbol, asOf) : null;
    }

    // Public-only preselection. These sockets cannot mark a trading subscription healthy, populate a
    // decision snapshot or authorize an entry. Candidate coverage never limits the actual scan.
    private record DepthPlan(Set<String> first, Set<String> second, Instant expires) {
        Set<String> targets(int lane, Instant now) {
            return now.isBefore(expires) ? lane == 0 ? first : second : Set.of();
        }
    }

    private volatile DepthPlan depthPlan = new DepthPlan(Set.of(),Set.of(),Instant.EPOCH);
    private final EndpointSession depthOne = new EndpointSession("scout-depth-1",List.of("books"),0);
    private final EndpointSession depthTwo = new EndpointSession("scout-depth-2",List.of("books"),1);

    public void prepareScanBooks(List<String> candidates) {
        if (!properties.ws().enabled() || asyncIoPool.isShutdown()) return;
        var selected = new java.util.LinkedHashSet<String>();
        for (String candidate : candidates) {
            if (candidate != null && candidate.matches("[A-Z0-9]{1,24}-USDT-SWAP")) selected.add(candidate);
            if (selected.size() == 40) break;
        }
        var now = clock.instant();
        var previous = depthPlan;
        // Keep a candidate on its original socket when ranks change.
        var first = new HashSet<>(previous.targets(0,now));
        var second = new HashSet<>(previous.targets(1,now));
        first.retainAll(selected);
        second.retainAll(selected);
        for (var id : selected) {
            if (!first.contains(id) && !second.contains(id)) (first.size() < 20 ? first : second).add(id);
        }
        depthPlan = new DepthPlan(Set.copyOf(first),Set.copyOf(second),now.plusSeconds(600));
    }

    public MarketEvent.BookEvent scanBook(String symbol) {
        if (symbol == null || !properties.ws().enabled() || pulse == null || !pulse.trusted(symbol)) return null;
        var now = clock.instant();
        var plan = depthPlan;
        var lane = plan.targets(0,now).contains(symbol) ? depthOne :
                plan.targets(1,now).contains(symbol) ? depthTwo : null;
        if (lane == null) return null;
        var book = lane.screen(symbol,now);
        if (book == null) return null;
        if (desiredSymbols.contains(symbol)) {
            // Do not let the optional stream override a gap or more recent trading quote.
            var top = prefilterBook(symbol);
            if (top == null || book.eventTime().isBefore(top.eventTime())
                    || !consistent(book.bids(),top.bids()) || !consistent(book.asks(),top.asks())) return null;
        }
        return plan == depthPlan && pulse.trusted(symbol) ? book : null;
    }

    private static boolean consistent(List<MarketEvent.BookLevel> full,List<MarketEvent.BookLevel> top) {
        if (top == null || top.size() != 5) return false;
        for (int i=0;i<5;i++) {
            if (full.get(i).price().compareTo(top.get(i).price()) != 0
                    || full.get(i).size().compareTo(top.get(i).size()) != 0) return false;
        }
        return true;
    }

    private void maintainDepth(EndpointSession session,Instant now) {
        var target = session.target();
        if (target.isEmpty()) {
            if (session.socket != null || session.connecting) session.close();
        } else maintainScout(session,target,true,now);
    }

    public MarketEvent.BookEvent prefilterBook(String symbol) {
        var feed = health;
        if (feed == null || !properties.ws().enabled() || !desiredSymbols.contains(symbol)
                || publicSession.socket == null || businessSession.socket == null) return null;
        return feed.prefilterBook(symbol);
    }

    /** Public trading feed status excludes research-only subscriptions. */
    public String tradingStatus() {
        if (!properties.ws().enabled() && !started) return "DISABLED";
        if (desiredSymbols.isEmpty()) return "IDLE";
        if (publicSession.socket == null || businessSession.socket == null)
            return publicSession.connecting || businessSession.connecting ? "CONNECTING" : "DISCONNECTED";
        if (health == null || pulse == null || desiredSymbols.stream().anyMatch(s -> !pulse.trusted(s)))
            return "DEGRADED";
        return "CONNECTED";
    }

    @Override
    public Set<String> subscribedSymbols() {
        return Set.copyOf(desiredSymbols);
    }

    @Override
    public void start() {
        started = true;
        if (health != null) health.desired(desiredSymbols);
        maintainConnections();
    }

    @Override
    @PreDestroy
    public void stop() {
        started = false;
        if (health != null) health.close();
        publicSession.close();
        businessSession.close();
        depthPlan = new DepthPlan(Set.of(),Set.of(),Instant.EPOCH);
        depthOne.close();
        depthTwo.close();
        setScoutSymbols(Set.of());
        setScoutCandleSymbols(Set.of());
        flushConfirmedCandles();
        asyncIoPool.shutdownNow();
    }

    @Scheduled(fixedDelay = 1000L, initialDelay = 5000L)
    public void maintainConnections() {
        if (!properties.ws().enabled() && !started) {
            return;
        }
        Instant now = clock.instant();
        if (!desiredSymbols.isEmpty()) {
            publicSession.maintain(resolveUri(true), now);
            businessSession.maintain(resolveUri(false), now);
            if (health != null) health.maintain();
        }
        maintainScout(scoutSession, scoutSymbols, true, now);
        maintainScout(barSession, barSymbols, false, now);
        maintainDepth(depthOne,now);
        maintainDepth(depthTwo,now);
    }

    // Stagger the optional connections and coalesce frequent rescans into bounded batches.
    private void maintainScout(EndpointSession session, Set<String> target, boolean publicUri, Instant now) {
        if (target.isEmpty()) return;
        if (session.socket == null && !session.connecting) {
            if (now.isBefore(nextScoutConnection) || now.isBefore(session.nextReconnectAt)) return;
            nextScoutConnection = now.plusMillis(1100);
        }
        session.maintain(resolveUri(publicUri),now);
        session.syncSymbols(target);
    }

    @Scheduled(fixedDelay = 1000L, initialDelay = 5000L)
    void scheduleCandleFlush() {
        if (pendingCandleFlush.isEmpty() || !flushing.compareAndSet(false,true)) return;
        try {
            asyncIoPool.execute(() -> {
                try { flushConfirmedCandles(); }
                finally { flushing.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            flushing.set(false);
        }
    }

    public void flushConfirmedCandles() {
        if (candle1mService == null || pendingCandleFlush.isEmpty()) {
            return;
        }
        Map<String, List<MarketCandle1mEntity>> bySymbol = new ConcurrentHashMap<>();
        MarketCandle1mEntity item;
        int drained = 0;
        while (drained < 500 && (item = pendingCandleFlush.poll()) != null) {
            bySymbol.computeIfAbsent(item.getSymbol(), k -> new ArrayList<>()).add(item);
            drained++;
        }
        bySymbol.forEach((sym, list) -> {
            try {
                candle1mService.upsertCandles(sym, list);
            } catch (RuntimeException ex) {
                log.warn("Async 1m candle flush failed symbol={} count={}: {}", sym, list.size(), ex.getMessage());
            }
        });
    }

    /**
     * 解析并处理一条原始 OKX WS JSON 文本帧（package-private 便于单元测试与故障注入）。
     */
    void handleRawMessage(String endpointName, String raw) {
        handleRawMessage(endpointName, raw, null,System.nanoTime(),clock.instant());
    }

    private void handleRawMessage(String endpointName, String raw, WebSocket source,long receivedNanos,Instant now) {
        if (raw == null || raw.isBlank() || "pong".equals(raw)) {
            return;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (Exception ex) {
            droppedCounter.increment();
            return;
        }
        String event = root.path("event").asText("");
        var endpoint = "public".equals(endpointName) ? publicSession : "business".equals(endpointName) ? businessSession : null;
        if ("subscribe".equals(event) || "unsubscribe".equals(event)) {
            if (source != null && endpoint != null) endpoint.acknowledge(source,root);
            return;
        }
        if ("error".equals(event)) {
            log.warn("OKX realtime WS error endpoint={} code={}", endpointName, root.path("code").asText(""));
            if (source != null) {
                if (endpoint != null) endpoint.subscriptionFailed(source);
                if ("scout-bars".equals(endpointName)) barSession.subscriptionFailed(source);
                if ("scout".equals(endpointName)) scoutSession.subscriptionFailed(source);
            }
            droppedCounter.increment();
            return;
        }
        String channel = root.path("arg").path("channel").asText("");
        String instId = root.path("arg").path("instId").asText("").trim().toUpperCase(Locale.ROOT);
        JsonNode data = root.path("data");
        if (channel.isEmpty() || instId.isEmpty() || !data.isArray() || data.isEmpty()) {
            return;
        }
        if (endpoint != null && (!desiredSymbols.contains(instId) || !endpoint.channels.contains(channel))) return;
        if ("scout-bars".equals(endpointName)) {
            if (!"candle1m".equals(channel) || !barSymbols.contains(instId)) return;
            for (JsonNode row : data) {
                if (!"1".equals(row.path(8).asText())) continue;
                var bar = parseEvent(channel, instId, row, now);
                if (bar instanceof MarketEvent.CandleEvent c && c.confirmed()
                        && c.openTime().equals(c.openTime().truncatedTo(java.time.temporal.ChronoUnit.MINUTES))
                        && !c.openTime().plusSeconds(60).isAfter(now)) {
                    enqueueConfirmedCandle(c, "SCOUT_WS");
                }
            }
            return; // never update a strategy snapshot or invoke a trading callback
        }
        for (JsonNode row : data) {
            MarketEvent parsed = parseEvent(channel, instId, row, now);
            if (parsed == null) {
                droppedCounter.increment();
                continue;
            }
            if (parsed.eventTime() != null && !now.isBefore(parsed.eventTime())) {
                long latencyMs = Duration.between(parsed.eventTime(), now).toMillis();
                if (latencyMs >= 0 && latencyMs < 60_000L) {
                    messageLatencyTimer.record(latencyMs, TimeUnit.MILLISECONDS);
                }
            }
            if ("scout".equals(endpointName)) {
                if (parsed instanceof MarketEvent.TradeEvent trade && scoutSymbols.contains(instId)
                        && trade.tradeId() != null && trade.tradeId().matches("[A-Za-z0-9._-]{1,64}")) {
                    scoutTape.accept(trade);
                }
                continue;
            }
            if (endpoint == null || !validTradingFrame(parsed,row,now,source != null)) {
                droppedCounter.increment();
                continue;
            }
            boolean accepted = health == null ? stateStore.accept(parsed)
                    : health.accept(parsed,channel,sequence(row,"prevSeqId"),sequence(row,"seqId"),receivedNanos,
                    () -> source == null || source == endpoint.socket);
            if (!accepted) {
                droppedCounter.increment();
                continue;
            }
            if (parsed instanceof MarketEvent.CandleEvent ce && ce.confirmed()) {
                enqueueConfirmedCandle(ce, "WS_BUSINESS");
            }
            dispatchToListeners(instId, parsed);
        }
    }

    private static Long sequence(JsonNode row, String name) {
        if (!row.hasNonNull(name) || row.path(name).asText().isBlank()) return null;
        return row.path(name).asLong(Long.MIN_VALUE);
    }

    private static boolean validTradingFrame(MarketEvent event,JsonNode row,Instant now,boolean live) {
        if (row.hasNonNull("instId") && !event.symbol().equals(row.path("instId").asText())) return false;
        var prev = sequence(row,"prevSeqId");
        var seq = sequence(row,"seqId");
        if (seq != null && seq < 0 || prev != null && (prev < -1 || seq == null)) return false;
        if (event.eventTime().isAfter(now)) return false;
        if (event instanceof MarketEvent.TradeEvent trade && trade.tradeId().isBlank()) return false;
        if (event instanceof MarketEvent.CandleEvent candle) {
            if (candle.openTime().isAfter(now) || live && candle.openTime().toEpochMilli() % 60_000 != 0) return false;
            if (candle.confirmed() && (candle.openTime().plusSeconds(60).isAfter(now)
                    || com.example.quant.pit.PitCandleView.confirmed(candle).isEmpty())) return false;
        }
        return true;
    }

    private MarketEvent parseEvent(String channel, String instId, JsonNode row, Instant now) {
        try {
            if ("mark-price".equals(channel)) {
                Instant ts = parseMillis(row.path("ts").asText(""));
                BigDecimal px = parseDecimal(row.path("markPx").asText(""));
                if (!instId.equals(row.path("instId").asText("")) || ts == null || ts.isAfter(now)
                        || px == null || px.signum() <= 0)
                    return null;
                return new MarketEvent.MarkEvent(instId,px,ts,now);
            }
            if ("tickers".equals(channel)) {
                Instant ts = parseMillis(row.path("ts").asText(""));
                BigDecimal last = parseDecimal(row.path("last").asText(""));
                BigDecimal bid = parseDecimal(row.path("bidPx").asText(""));
                BigDecimal ask = parseDecimal(row.path("askPx").asText(""));
                BigDecimal vol24h = parseDecimal(row.path("volCcy24h").asText(""));
                if (ts == null || last == null) return null;
                return new MarketEvent.TickEvent(instId, last, bid, ask, vol24h, ts, now);
            }
            if ("books5".equals(channel)) {
                Instant ts = parseMillis(row.path("ts").asText(""));
                List<MarketEvent.BookLevel> bids = parseLevels(row.path("bids"));
                List<MarketEvent.BookLevel> asks = parseLevels(row.path("asks"));
                Long checksum = row.has("checksum") ? row.path("checksum").asLong() : null;
                if (ts == null || bids.isEmpty() || asks.isEmpty()) return null;
                return new MarketEvent.BookEvent(instId, bids, asks, checksum, ts, now);
            }
            if ("trades".equals(channel)) {
                Instant ts = parseMillis(row.path("ts").asText(""));
                String tradeId = row.path("tradeId").asText("");
                String side = row.path("side").asText("");
                BigDecimal px = parseDecimal(row.path("px").asText(""));
                BigDecimal sz = parseDecimal(row.path("sz").asText(""));
                if (ts == null || px == null || sz == null) return null;
                return new MarketEvent.TradeEvent(instId, tradeId, side, px, sz, ts, now);
            }
            if (channel.startsWith("candle") && row.isArray() && row.size() >= 9) {
                Instant openTime = parseMillis(row.get(0).asText(""));
                BigDecimal open = parseDecimal(row.get(1).asText(""));
                BigDecimal high = parseDecimal(row.get(2).asText(""));
                BigDecimal low = parseDecimal(row.get(3).asText(""));
                BigDecimal close = parseDecimal(row.get(4).asText(""));
                BigDecimal vol = parseDecimal(row.get(5).asText(""));
                boolean confirmed = "1".equals(row.get(8).asText("0"));
                if (openTime == null || open == null || high == null || low == null || close == null || vol == null) {
                    return null;
                }
                return new MarketEvent.CandleEvent(instId, channel.substring("candle".length()),
                        // OKX 的盘中帧只有桶起点和本地到达时间，没有这一笔价格的交易所时间。
                        openTime, open, high, low, close, vol, confirmed, confirmed ? now : openTime, now);
            }
        } catch (RuntimeException ex) {
            return null;
        }
        return null;
    }

    private void enqueueConfirmedCandle(MarketEvent.CandleEvent ce, String source) {
        MarketCandle1mEntity e = new MarketCandle1mEntity();
        e.setSymbol(ce.symbol());
        e.setOpenTime(ce.openTime());
        e.setOpenPrice(ce.open());
        e.setHighPrice(ce.high());
        e.setLowPrice(ce.low());
        e.setClosePrice(ce.close());
        e.setVolume(ce.volume());
        e.setConfirmed(true);
        e.setSource(source);
        e.setCreatedAt(ce.receivedAt());
        if (!e.validOhlcv() || "SCOUT_WS".equals(source) && pendingCandleFlush.size() >= 512) {
            droppedCounter.increment();
            return;
        }
        if (candle1mService != null && !pendingCandleFlush.offer(e)) {
            droppedCounter.increment();
            if (pulse != null) pulse.count("market_persist_rejected");
        }
    }

    private void dispatchToListeners(String symbol, MarketEvent event) {
        List<MarketEventListener> listeners = listenersBySymbol.get(symbol);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (MarketEventListener listener : listeners) {
            try {
                listener.onEvent(event);
            } catch (RuntimeException ex) {
                log.warn("MarketEventListener error symbol={}: {}", symbol, ex.getMessage());
            }
        }
    }

    private void syncSubscriptions() {
        if (health != null && (started || properties.ws().enabled())) health.desired(desiredSymbols);
        if (desiredSymbols.isEmpty()) {
            publicSession.close();
            businessSession.close();
            return;
        }
        publicSession.syncSymbols(desiredSymbols);
        businessSession.syncSymbols(desiredSymbols);
    }

    private void triggerReconnectBackfill(Set<String> symbols) {
        if (candle1mService == null || symbols == null || symbols.isEmpty()) {
            return;
        }
        backfillCounter.increment();
        for (String sym : symbols) {
            try {
                asyncIoPool.execute(() -> {
                try {
                    candle1mService.backfillFromOkxRest(sym, 30);
                } catch (RuntimeException ex) {
                    log.warn("Reconnect 1m backfill failed symbol={}: {}", sym, ex.getMessage());
                }
                });
            } catch (java.util.concurrent.RejectedExecutionException full) {
                droppedCounter.increment();
            }
        }
    }

    private URI resolveUri(boolean isPublic) {
        boolean isDemo = tradingProperties == null || tradingProperties.mode() == TradingMode.DEMO
                || tradingProperties.mode() == TradingMode.DISABLED;
        String raw = isPublic
                ? (isDemo ? properties.ws().demoPublicUrl() : properties.ws().publicUrl())
                : (isDemo ? properties.ws().demoBusinessUrl() : properties.ws().businessUrl());
        return URI.create(raw);
    }

    private long nextBackoffMs(int attempt) {
        List<Long> table = properties.ws().reconnectBackoffMs();
        long base = table.get(Math.min(Math.max(0, attempt), table.size() - 1));
        long jitter = (long) (base * ThreadLocalRandom.current().nextDouble(0.0, 0.25));
        return base + jitter;
    }

    private static List<MarketEvent.BookLevel> parseLevels(JsonNode arr) {
        List<MarketEvent.BookLevel> levels = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode item : arr) {
                if (item.isArray() && item.size() >= 2) {
                    BigDecimal px = parseDecimal(item.get(0).asText(""));
                    BigDecimal sz = parseDecimal(item.get(1).asText(""));
                    if (px != null && sz != null) {
                        levels.add(new MarketEvent.BookLevel(px, sz));
                    }
                }
            }
        }
        return List.copyOf(levels);
    }

    private static Instant parseMillis(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Instant.ofEpochMilli(Long.parseLong(raw.trim()));
    }

    private static BigDecimal parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return new BigDecimal(raw.trim());
    }

    final class EndpointSession {
        private final String name;
        private final List<String> channels;
        private final Set<String> activeSubs = ConcurrentHashMap.newKeySet();
        private record Pending(String operation,Instant since) {}
        private final Map<String,Pending> pending = new java.util.HashMap<>();
        private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
        private Instant connectingAt;
        private volatile WebSocket socket;
        private volatile Instant lastMessageAt = Instant.EPOCH;
        private volatile Instant lastPingAt = Instant.EPOCH;
        private volatile Instant nextReconnectAt = Instant.EPOCH;
        private volatile boolean connecting;
        private int reconnectAttempt;
        private boolean everConnected;
        private Instant nextSubscription = Instant.EPOCH;
        private CompletableFuture<WebSocket> writes;

        private final int depthLane;
        private final Map<String, ScanOrderBook> depth = new ConcurrentHashMap<>();

        private MarketEvent.BookEvent screen(String symbol,Instant now) {
            var source = socket;
            var ladder = depth.get(symbol);
            if (source == null || ladder == null) return null;
            var quote = ladder.quote(now);
            return socket == source && depth.get(symbol) == ladder ? quote : null;
        }

        private void depthMessage(WebSocket source, String text, Instant received) {
            if ("pong".equals(text) || socket != source) return;
            try {
                var root = objectMapper.readTree(text);
                String event = root.path("event").asText();
                if ("subscribe".equals(event) || "unsubscribe".equals(event)) {
                    acknowledge(source,root);
                    return;
                }
                var arg = root.path("arg");
                String symbol = arg.path("instId").asText("");
                if ("notice".equals(event)) return;
                if (!event.isEmpty() || !"books".equals(arg.path("channel").asText()) || symbol.isBlank())
                    throw new IllegalArgumentException("unexpected scan frame");
                var ladder = depth.get(symbol);
                // Never process a frame from before confirmation, after removal or from a previous socket.
                if (ladder == null || socket != source) return;
                var rows = root.path("data");
                if (!rows.isArray() || rows.size() != 1 ||
                        !ladder.apply(root.path("action").asText(),rows.get(0),received)) {
                    if (pulse != null) pulse.count("scan_depth_gap");
                    subscriptionFailed(source);
                }
            } catch (Exception malformed) {
                if (pulse != null) pulse.count("scan_depth_invalid");
                subscriptionFailed(source);
            }
        }

        private Set<String> target() {
            if (depthLane >= 0) return depthPlan.targets(depthLane,clock.instant());
            return switch (name) {
                case "scout" -> scoutSymbols;
                case "scout-bars" -> barSymbols;
                default -> desiredSymbols;
            };
        }

        EndpointSession(String name, List<String> channels) {
            this(name,channels,-1);
        }

        EndpointSession(String name,List<String> channels,int depthLane) {
            this.depthLane = depthLane;
            this.name = name;
            this.channels = channels;
        }

        synchronized void maintain(URI uri, Instant now) {
            if (socket != null) {
                if (depthLane >= 0 && depth.values().stream().anyMatch(ladder -> ladder.stalled(now))) {
                    if (pulse != null) pulse.count("scan_depth_timeout");
                    subscriptionFailed(socket);
                    return;
                }
                if (!pending.isEmpty() && pending.values().stream()
                        .anyMatch(item -> !now.isBefore(item.since().plusSeconds(10)))) {
                    if (pulse != null) pulse.count("market_subscription_timeout");
                    subscriptionFailed(socket);
                    return;
                }
                long silentSec = Duration.between(lastMessageAt, now).toSeconds();
                if (silentSec >= properties.ws().heartbeatTimeoutSeconds()) {
                    log.warn("OKX realtime WS stale endpoint={} silentSec={}, aborting", name, silentSec);
                    socket.abort();
                    onDisconnected(now);
                    return;
                }
                if (Duration.between(lastPingAt, now).toSeconds() >= properties.ws().heartbeatIntervalSeconds()) {
                    lastPingAt = now;
                    sendText("ping");
                }
                return;
            }
            if (connecting && connectingAt != null && !now.isBefore(connectingAt.plusSeconds(10))) {
                onDisconnected(now);
            }
            if (connecting || now.isBefore(nextReconnectAt)) {
                return;
            }
            connecting = true;
            connectingAt = now;
            long attempt = generation.incrementAndGet();
            StringBuilder buffer = new StringBuilder();
            connector.connect(uri, new WebSocket.Listener() {
                @Override
                public void onOpen(WebSocket ws) {
                    synchronized (EndpointSession.this) {
                        if (attempt != generation.get() || !connecting || socket != null) {
                            ws.abort();
                            return;
                        }
                        socket = ws;
                        connecting = false;
                        lastMessageAt = clock.instant();
                        lastPingAt = clock.instant();
                        boolean wasReconnect = everConnected;
                        everConnected = true;
                        pending.clear();
                        activeSubs.clear();
                        writes = CompletableFuture.completedFuture(ws);
                        nextSubscription = Instant.EPOCH;
                        if (target().isEmpty()) {
                            close();
                            return;
                        }
                        syncSymbols(target());
                        if (health == null && wasReconnect && "business".equals(name)) {
                            triggerReconnectBackfill(Set.copyOf(desiredSymbols));
                        }
                    }
                    ws.request(1);
                }

                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    long receivedNanos = System.nanoTime();
                    Instant now = clock.instant();
                    if (socket != ws) return null;
                    if (data.length() > 1_048_576 - buffer.length()) {
                        subscriptionFailed(ws);
                        return null;
                    }
                    buffer.append(data);
                    if (last) {
                        String msg = buffer.toString();
                        buffer.setLength(0);
                        if (socket != ws || generation.get() != attempt) return null;
                        lastMessageAt = now;
                        if (depthLane >= 0) {
                            try { depthMessage(ws,msg,now); }
                            finally {
                                if (pulse != null && !"pong".equals(msg))
                                    pulse.measure("scan_depth",System.nanoTime()-receivedNanos);
                            }
                        } else handleRawMessage(name, msg, ws,receivedNanos,now);
                        if (socket != ws) return null;
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                    disconnectedIfCurrent(ws);
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    log.warn("OKX realtime WS error endpoint={} cause={}", name, error.getClass().getSimpleName());
                    disconnectedIfCurrent(ws);
                }
            }).whenComplete((ws, err) -> {
                if (err != null) {
                    synchronized (EndpointSession.this) {
                        if (generation.get() == attempt) onDisconnected(clock.instant());
                    }
                }
            });
        }

        // A successful text write is not an exchange acknowledgement. A rejected batch can
        // leave a socket answering pings forever. Only reset the affected endpoint.
        private synchronized void subscriptionFailed(WebSocket ws) {
            if (socket != ws) return;
            onDisconnected(clock.instant());
            ws.abort();
        }

        private synchronized void disconnectedIfCurrent(WebSocket ws) {
            if (socket == ws) onDisconnected(clock.instant());
        }

        private synchronized void acknowledge(WebSocket ws, JsonNode root) {
            if (socket != ws) return;
            if (!"0".equals(root.path("code").asText("0"))) {
                subscriptionFailed(ws);
                return;
            }
            String symbol = root.path("arg").path("instId").asText("");
            String channel = root.path("arg").path("channel").asText("");
            var request = pending.get(symbol + "/" + channel);
            if (request == null || !request.operation().equals(root.path("event").asText())) return;
            pending.remove(symbol + "/" + channel);
            if (depthLane >= 0) {
                if ("subscribe".equals(request.operation()) && activeSubs.contains(symbol))
                    depth.put(symbol,new ScanOrderBook(symbol,clock.instant(),
                            tradingProperties != null && tradingProperties.mode() == TradingMode.LIVE ? "LIVE" : "DEMO",
                            clock::instant));
                else depth.remove(symbol);
            } else if ("subscribe".equals(request.operation()) && desiredSymbols.contains(symbol) && health != null)
                health.acknowledged(symbol,channel);
            if (pending.isEmpty()) reconnectAttempt = 0;
        }

        synchronized void syncSymbols(Set<String> target) {
            Instant now = clock.instant();
            boolean research = name.startsWith("scout");
            if (socket == null || research && now.isBefore(nextSubscription)) return;
            if (depthLane >= 0 && !pending.isEmpty()) return;
            if (research) target = target();
            Set<String> toAdd = new HashSet<>(target);
            toAdd.removeAll(activeSubs);
            Set<String> toRemove = new HashSet<>(activeSubs);
            toRemove.removeAll(target);

            if (research && (!toAdd.isEmpty() || !toRemove.isEmpty())) nextSubscription = now.plusSeconds(20);
            if (depthLane >= 0 && !toRemove.isEmpty()) {
                toRemove.forEach(depth::remove);
                activeSubs.removeAll(toRemove);
                sendOp("unsubscribe",toRemove);
                if (socket == null) return;
            }
            if (!toAdd.isEmpty()) {
                sendOp("subscribe", toAdd);
                activeSubs.addAll(toAdd);
            }
            if (depthLane < 0 && !toRemove.isEmpty()) {
                sendOp("unsubscribe", toRemove);
                activeSubs.removeAll(toRemove);
            }
        }

        synchronized void close() {
            generation.incrementAndGet();
            depth.clear();
            connecting = false;
            pending.clear();
            if (socket != null) {
                socket.abort();
                socket = null;
            }
            activeSubs.clear();
        }

        private synchronized void onDisconnected(Instant now) {
            generation.incrementAndGet();
            depth.clear();
            pending.clear();
            if (socket != null) {
                socket = null;
            }
            if (health != null && !name.startsWith("scout")) health.disconnected(channels);
            connecting = false;
            activeSubs.clear();
            disconnectCounter.increment();
            long delayMs = nextBackoffMs(reconnectAttempt++);
            nextReconnectAt = now.plusMillis(delayMs);
        }

        // java.net.http.WebSocket permits one outstanding text send. In a rotation,
        // subscribe and unsubscribe must complete in order, including concurrent heartbeats.
        private void sendText(String payload) {
            var current = socket;
            if (current == null) return;
            writes = writes.thenCompose(ws -> ws.sendText(payload, true));
            writes.whenComplete((ws, error) -> {
                if (error != null) {
                    disconnectedIfCurrent(current);
                    current.abort();
                }
            });
        }

        private void sendOp(String op, Set<String> symbols) {
            if (!name.startsWith("scout") && symbols.size() > 16) {
                var ordered = List.copyOf(symbols);
                for (int i = 0; i < ordered.size() && socket != null; i += 16)
                    sendOp(op,Set.copyOf(ordered.subList(i,Math.min(ordered.size(),i + 16))));
                return;
            }
            try {
                ObjectNode root = objectMapper.createObjectNode();
                root.put("op", op);
                ArrayNode args = root.putArray("args");
                for (String sym : symbols) {
                    for (String ch : channels) {
                        args.addObject().put("channel", ch).put("instId", sym);
                        if (depthLane >= 0 || !name.startsWith("scout")) pending.put(sym + "/" + ch,new Pending(op,clock.instant()));
                    }
                }
                sendText(objectMapper.writeValueAsString(root));
            } catch (Exception ex) {
                log.warn("OKX realtime WS sendOp failed endpoint={} op={}: {}", name, op, ex.getMessage());
                if (socket != null) subscriptionFailed(socket);
            }
        }
    }
}

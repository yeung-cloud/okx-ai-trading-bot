package com.example.quant.agent.market;

import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxInstrumentRulesService;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class OrderBookLiquidityService {
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    private final OkxRestClient okxRestClient;
    private final AgentProperties agentProperties;
    private final OkxInstrumentRulesProvider instrumentRulesProvider;

    public OrderBookLiquidityService(OkxRestClient okxRestClient, AgentProperties agentProperties) {
        this(okxRestClient, agentProperties, new OkxInstrumentRulesService(okxRestClient));
    }

    @Autowired
    public OrderBookLiquidityService(OkxRestClient okxRestClient, AgentProperties agentProperties,
                                     OkxInstrumentRulesProvider instrumentRulesProvider) {
        this.okxRestClient = okxRestClient;
        this.agentProperties = agentProperties;
        this.instrumentRulesProvider = instrumentRulesProvider;
    }

    // Detached data sources may supply their own updates. A configured terminal with
    // sockets disabled only needs the initial availability check per contract.
    private java.util.function.BooleanSupplier updates = () -> true;

    @Autowired(required = false)
    void observeMarketUpdates(com.example.quant.config.RealtimeProperties config) {
        updates = config.ws()::enabled;
    }

    public boolean prefilterCanRefresh() { return updates.getAsBoolean(); }

    private Function<String,BookEvent> tradingBook;
    private Function<String,BookEvent> depthBook;
    private java.util.function.Consumer<List<String>> depthSelection;
    private com.example.quant.latency.ExecutionPulse pulse;

    @Autowired
    void tradingSource(org.springframework.beans.factory.ObjectProvider<com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient> source,
                       com.example.quant.latency.ExecutionPulse pulse) {
        this.pulse = pulse;
        depthSelection = ids -> {
            var ws = source.getIfAvailable();
            if (ws != null) ws.prepareScanBooks(ids);
        };
        depthBook = symbol -> {
            var ws = source.getIfAvailable();
            return ws == null ? null : ws.scanBook(symbol);
        };
        selectFrom(symbol -> {
            var ws = source.getIfAvailable();
            return ws == null ? null : ws.prefilterBook(symbol);
        });
    }

    void selectFrom(Function<String,BookEvent> source) { tradingBook = source; }

    /** Update the next public observation set. Never wait for subscription, data or an acknowledgement here. */
    public void preparePrefilter(List<String> ids) {
        if (depthSelection == null) return;
        try { depthSelection.accept(ids); }
        catch (RuntimeException unavailable) { if (pulse != null) pulse.count("scan_depth_unavailable"); }
    }

    /** Use five levels only when they span the full price band. Otherwise require the exact
     * 50 levels used by snapshot(). Live execution still takes a separate REST observation. */
    public OrderBookLiquiditySnapshot prefilter(String id) {
        var quick = screen(id,tradingBook,5);
        return quick != null ? quick : screen(id,depthBook,50);
    }

    private OrderBookLiquiditySnapshot screen(String id, Function<String,BookEvent> source, int levels) {
        if (source == null) return null;
        try {
            var book = source.apply(id);
            if (book == null || !id.equals(book.symbol()) || book.eventTime() == null || book.receivedAt() == null
                    || !ordered(book.bids(),true,levels) || !ordered(book.asks(),false,levels)) return null;
            var rules = instrumentRulesProvider.cachedRules(id);
            if (rules == null || !id.equals(rules.instId())) return null;
            var bid = book.bids().get(0).price();
            var ask = book.asks().get(0).price();
            if (ask.compareTo(bid) <= 0) return null;
            var band = band(bid,ask);
            if (levels == 5 && (book.bids().get(4).price().compareTo(band.floor()) > 0
                    || book.asks().get(4).price().compareTo(band.ceiling()) < 0)) return null;
            var result = summarize(id,bid,ask,band,depth(book.bids(),band.floor(),true,rules),
                    depth(book.asks(),band.ceiling(),false,rules),book.eventTime());
            // Recheck feed identity, health, age and contract revision after computing both sides.
            if (source.apply(id) != book || !rules.equals(instrumentRulesProvider.cachedRules(id))) return null;
            if (pulse != null && levels == 50) pulse.count("prefilter_depth");
            if (pulse != null) pulse.count("prefilter_ws");
            return result;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean ordered(List<BookLevel> levels,boolean bid,int count) {
        if (levels == null || levels.size() != count) return false;
        BigDecimal previous = null;
        for (var level : levels) {
            if (level.price().signum() <= 0 || level.size().signum() <= 0 || previous != null &&
                    (bid ? previous.compareTo(level.price()) <= 0 : previous.compareTo(level.price()) >= 0)) return false;
            previous = level.price();
        }
        return true;
    }

    private static BigDecimal depth(List<BookLevel> levels,BigDecimal boundary,boolean bid,OkxInstrumentRules rules) {
        BigDecimal sum = BigDecimal.ZERO;
        for (var level : levels) {
            if (bid ? level.price().compareTo(boundary) < 0 : level.price().compareTo(boundary) > 0) break;
            sum = sum.add(notional(level.price(),level.size(),rules));
        }
        return sum.setScale(4,RoundingMode.HALF_UP);
    }

    public void prefilterCompleted(long elapsedNanos) {
        if (pulse != null) pulse.measure("scan_book_filter",elapsedNanos);
    }

    public void prefilterRest() {
        if (pulse != null) pulse.count("prefilter_rest");
    }

    public OrderBookLiquiditySnapshot snapshot(String instId) {
        return snapshot(instId, null);
    }

    public OrderBookLiquiditySnapshot snapshot(String instId, Duration timeout) {
        try {
            String path = "/api/v5/market/books?instId=" + OkxRestClient.encode(instId) + "&sz=50";
            JsonNode root = timeout == null ? okxRestClient.publicGet(path) : okxRestClient.publicGet(path, timeout);
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                return OrderBookLiquiditySnapshot.unavailable(instId, "OKX订单簿为空");
            }
            JsonNode book = data.get(0);
            JsonNode bids = book.path("bids");
            JsonNode asks = book.path("asks");
            if (!bids.isArray() || bids.isEmpty() || !asks.isArray() || asks.isEmpty()) {
                return OrderBookLiquiditySnapshot.unavailable(instId, "OKX订单簿缺少买卖盘");
            }

            BigDecimal bestBid = price(bids.get(0));
            BigDecimal bestAsk = price(asks.get(0));
            if (bestBid.signum() <= 0 || bestAsk.signum() <= 0 || bestAsk.compareTo(bestBid) <= 0) {
                return OrderBookLiquiditySnapshot.unavailable(instId, "OKX订单簿买卖一价格无效");
            }

            var band = band(bestBid,bestAsk);
            OkxInstrumentRules rules = instrumentRulesProvider.rules(instId);
            long timestamp = book.path("ts").asLong();
            return summarize(instId,bestBid,bestAsk,band,depthWithin(bids,band.floor(),true,rules),
                    depthWithin(asks,band.ceiling(),false,rules),timestamp > 0 ? Instant.ofEpochMilli(timestamp) : null);
        } catch (RuntimeException ex) {
            return OrderBookLiquiditySnapshot.unavailable(instId, "OKX订单簿或合约规则获取失败：" + ex.getMessage());
        }
    }

    private record Band(BigDecimal mid,BigDecimal spread,BigDecimal max,BigDecimal floor,BigDecimal ceiling) {}

    private Band band(BigDecimal bid,BigDecimal ask) {
        var mid = bid.add(ask).divide(BigDecimal.valueOf(2),12,RoundingMode.HALF_UP);
        var spread = ask.subtract(bid).multiply(TEN_THOUSAND).divide(mid,4,RoundingMode.HALF_UP);
        var max = agentProperties.market().maxSpreadBps();
        var range = max.divide(TEN_THOUSAND,12,RoundingMode.HALF_UP);
        return new Band(mid,spread,max,mid.multiply(BigDecimal.ONE.subtract(range)),mid.multiply(BigDecimal.ONE.add(range)));
    }

    private OrderBookLiquiditySnapshot summarize(String id,BigDecimal bid,BigDecimal ask,Band band,
                                                  BigDecimal bidDepth,BigDecimal askDepth,Instant observed) {
        BigDecimal minDepth = agentProperties.market().minDepthUsdt();
        String reason = "";
        if (band.spread().compareTo(band.max()) > 0) reason = "spread_bps_above_" + band.max().stripTrailingZeros().toPlainString();
        else if (bidDepth.min(askDepth).compareTo(minDepth) < 0) reason = "depth_usdt_below_" + minDepth.stripTrailingZeros().toPlainString();
        boolean allowed = reason.isEmpty();
        var slip = allowed ? band.spread().divide(BigDecimal.valueOf(2),4,RoundingMode.HALF_UP) : band.max().add(BigDecimal.ONE);
        return new OrderBookLiquiditySnapshot(id,bid,ask,band.mid(),band.spread(),bidDepth,askDepth,slip,allowed,reason,observed);
    }

    private static BigDecimal notional(BigDecimal price, BigDecimal contracts, OkxInstrumentRules rules) {
        BigDecimal base = contracts.multiply(rules.contractValue());
        boolean quote = rules.contractValueCurrency().equalsIgnoreCase("USDT")
                || rules.contractValueCurrency().equalsIgnoreCase("USD") || rules.contractValueCurrency().equalsIgnoreCase("USDC");
        return quote ? base : price.multiply(base);
    }

    private static BigDecimal depthWithin(JsonNode levels, BigDecimal boundaryPrice, boolean bidSide,
                                          OkxInstrumentRules rules) {
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode level : levels) {
            BigDecimal price = price(level);
            if (price.signum() <= 0) {
                continue;
            }
            boolean included = bidSide ? price.compareTo(boundaryPrice) >= 0 : price.compareTo(boundaryPrice) <= 0;
            if (!included) {
                continue;
            }
            sum = sum.add(notional(price,size(level),rules));
        }
        return sum.setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal price(JsonNode level) {
        return decimal(level, 0);
    }

    private static BigDecimal size(JsonNode level) {
        return decimal(level, 1);
    }

    private static BigDecimal decimal(JsonNode node, int index) {
        if (!node.isArray() || node.size() <= index) {
            return BigDecimal.ZERO;
        }
        String value = node.get(index).asText("0");
        if (value == null || value.isBlank()) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(value);
    }

}

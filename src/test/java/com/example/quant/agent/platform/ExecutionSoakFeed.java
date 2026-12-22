package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.realtime.live.TradingFeedHealth;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.example.quant.agent.platform.ExecutionSoakScenario.*;

/** Inject decoded frames into the production market and private-feed state machines. */
final class ExecutionSoakFeed implements AutoCloseable {
    private final ExecutionPulse pulse;
    private final ExecutionSoakMetrics metrics;
    private final InMemoryMarketStateStore store;
    private final TradingFeedHealth health;
    private final PrivateAccountSnapshots snapshots;
    private PrivateAccountSnapshots.Feed privateFeed;
    private Instant closed;
    private long sequence;
    private boolean disconnected;

    ExecutionSoakFeed(ExecutionPulse pulse, InMemoryMarketStateStore store, OkxMarketService market,
                      ExecutionSoakMetrics metrics) {
        this.metrics = metrics;
        this.pulse = pulse;
        this.store = store;
        health = new TradingFeedHealth(pulse, Clock.systemUTC(), store, market, ignored -> {});
        snapshots = new PrivateAccountSnapshots(pulse);
        health.desired(Set.of(ETH));
        closed = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        for (int i = 59; i >= 0; i--) {
            metrics.require(store.accept(bar(closed.minusSeconds(i*60L))), "warmup");
        }
        for (String c : List.of("tickers", "books5", "trades", "mark-price", "candle1m"))
            health.acknowledged(ETH,c);
        publish(false);
        metrics.require(pulse.trusted(ETH), "feed_initialization");
    }

    private MarketEvent.CandleEvent bar(Instant end) {
        return new MarketEvent.CandleEvent(ETH, "1m", end.minusSeconds(60), PRICE,n("100.1"),
                n("99.9"), PRICE, BigDecimal.TEN,true,end,end);
    }

    private void emit(MarketEvent event, String channel, Long previous, Long seq) {
        metrics.require(health.accept(event,channel,previous,seq,System.nanoTime(),()->true), "market_delivery");
        metrics.increment("market_events");
    }

    private void closeThrough(Instant now) {
        while (!closed.plusSeconds(60).isAfter(now)) {
            closed = closed.plusSeconds(60);
            emit(bar(closed), "candle1m", null, null);
        }
    }

    void publish(boolean sendTape) {
        Instant now = Instant.now();
        closeThrough(now);
        long next = ++sequence;
        pulse.clock(0, 0, now);
        emit(new MarketEvent.TickEvent(ETH,PRICE,n("99.99"),n("100.01"),BigDecimal.ONE,now,now),
                "tickers",null,null);
        if (sendTape) emit(new MarketEvent.TradeEvent(ETH,Long.toString(next),
                next%2 == 0 ? "buy":"sell", PRICE, BigDecimal.ONE, now,now),"trades",null,null);
        emit(new MarketEvent.MarkEvent(ETH,PRICE,now,now), "mark-price",null,null);
        if (!disconnected) {
            emit(new MarketEvent.BookEvent(ETH,List.of(new MarketEvent.BookLevel(n("99.99"),PRICE)),
                    List.of(new MarketEvent.BookLevel(n("100.01"),PRICE)),null,now,now),"books5",next-1,next);
        }
        health.maintain();
        // A minute may have closed during frame delivery.
        closeThrough(Instant.now());
        metrics.require(pulse.trusted(ETH) != disconnected, "feed_consistency");
    }

    void disconnect() {
        disconnected = true;
        health.disconnected(List.of("books5"));
        metrics.require(!pulse.trusted(ETH),"disconnect_not_blocked");
        metrics.increment("public_disconnect");
    }

    void reconnect() {
        health.acknowledged(ETH,"books5");
        metrics.require(!pulse.trusted(ETH), "ack_without_book");
        var at = Instant.now();
        var obsolete = new MarketEvent.TickEvent(ETH,n("500"),n("499"),n("501"),PRICE,at,at);
        metrics.require(!health.accept(obsolete,"tickers",null,null,System.nanoTime(),()->false), "old_socket_accepted");
        disconnected = false;
        publish(true);
        var view = store.decisionSnapshot(ETH,Instant.now());
        var book = view.latestBook();
        metrics.require(book != null && !book.eventTime().isBefore(at) && view.lastPrice().compareTo(PRICE) == 0
                && book.bids().get(0).price().compareTo(n("99.99")) == 0
                && book.asks().get(0).price().compareTo(n("100.01")) == 0, "reconnected_book");
        metrics.increment("public_reconnect");
    }

    void stale() {
        var old = Instant.now().minusSeconds(30);
        pulse.market(new MarketEvent.TickEvent(ETH,PRICE,PRICE,PRICE,BigDecimal.ONE,old,old));
        metrics.increment("expired_injected");
    }

    void privateReconnect(Wallet wallet) {
        AuthUserContext.runAs(owner(1), () -> {
            var old = privateFeed;
            if (old != null) {
                old.disconnect();
                metrics.require(snapshots.snapshot(owner(1),TradingMode.DEMO).orElseThrow().reconciliationRequired(),
                        "private_disconnect_trusted");
            }
            privateFeed = snapshots.begin(owner(1),TradingMode.DEMO,Clock.systemUTC());
            var order = wallet.position.deepCopy();
            var at = Instant.now();
            var size = order.path("accFillSz").asText();
            order.put("uTime",at.toEpochMilli()).put("tradeId","fixture-fill").put("fillSz",size);
            var frame = JSON.createArrayNode().add(order);
            if (old != null) metrics.require(!old.receive("orders",frame,at).changed(), "old_private_socket");
            long before = privateFeed.version();
            metrics.require(privateFeed.receive("orders",frame,at).changed(), "private_order_missing");
            metrics.require(!privateFeed.receive("orders",frame,at).changed(), "private_fill_replayed");
            var position = Map.of("instId",ETH,"posSide","net","mgnMode","isolated","pos",size,"uTime",at.toEpochMilli());
            metrics.require(privateFeed.receive("positions",JSON.valueToTree(List.of(position)),at).changed(),
                    "private_position_missing");
            privateFeed.reconciled(before,true);
            metrics.require(snapshots.snapshot(owner(1),TradingMode.DEMO).orElseThrow().reconciliationRequired(),
                    "stale_reconciliation");
            privateFeed.reconciled(privateFeed.version(),true);
            var current = snapshots.snapshot(owner(1),TradingMode.DEMO).orElseThrow();
            metrics.require(!current.reconciliationRequired() && current.orders().size() == 1 && current.fills().size() == 1
                    && current.positions().size() == 1 && current.orders().containsKey(wallet.agent.getActiveOrderId())
                    && n(current.positions().values().iterator().next().fields().get("pos"))
                        .compareTo(wallet.agent.getActiveContractSize()) == 0, "reconnected_position");
            metrics.require(snapshots.snapshot(owner(1),TradingMode.LIVE).isEmpty()
                    && snapshots.snapshot(owner(2),TradingMode.DEMO).isEmpty(), "snapshot_scope");
            metrics.increment("private_reconciled");
        });
    }

    @Override public void close() {
        if (privateFeed != null) privateFeed.release();
        health.close();
    }
}

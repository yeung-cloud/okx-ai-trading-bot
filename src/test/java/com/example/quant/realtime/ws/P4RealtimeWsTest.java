package com.example.quant.realtime.ws;

import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P4RealtimeWsTest {
    @Test
    void researchMinuteBarsUseADedicatedBusinessSocketAndNeverBecomeStrategyEvents() {
        Instant now = Instant.parse("2026-12-22T07:01:02Z");
        String symbol = "ETH-USDT-SWAP";
        var props = new RealtimeProperties();
        props.ws().setEnabled(true);
        var store = new InMemoryMarketStateStore();
        var ledger = org.mockito.Mockito.mock(com.example.quant.replay.MarketCandle1mService.class);
        var endpoints = new ArrayList<String>();
        var writes = new ArrayList<String>();
        var sockets = new ArrayList<java.net.http.WebSocket.Listener>();
        var connections = new ArrayList<java.net.http.WebSocket>();
        var client = new OkxRealtimeMarketWebSocketClient(props,
                new TradingProperties(TradingMode.DEMO, false, 120, false), store, ledger,
                new ObjectMapper(), new SimpleMeterRegistry(), (uri, listener) -> {
                    var ws = org.mockito.Mockito.mock(java.net.http.WebSocket.class);
                    org.mockito.Mockito.when(ws.sendText(org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.eq(true))).thenAnswer(call -> {
                        writes.add(call.getArgument(0).toString());
                        return CompletableFuture.completedFuture(ws);
                    });
                    endpoints.add(uri.toString());
                    sockets.add(listener);
                    connections.add(ws);
                    listener.onOpen(ws);
                    return CompletableFuture.completedFuture(ws);
                }, Clock.fixed(now, ZoneOffset.UTC));
        client.setScoutCandleSymbols(Set.of(symbol));
        client.maintainConnections();
        assertEquals(List.of(props.ws().demoBusinessUrl()), endpoints);
        assertEquals(1,writes.size());
        assertTrue(writes.get(0).contains("candle1m") && writes.get(0).contains(symbol));
        assertTrue(client.subscribedSymbols().isEmpty());

        var events = new ArrayList<MarketEvent>();
        client.subscribe(symbol, events::add);
        var closed = """
                {"arg":{"channel":"candle1m","instId":"ETH-USDT-SWAP"},
                 "data":[["OPEN","110","115","95","102","20","0","0","1"]]}
                """.replace("OPEN",String.valueOf(now.minusSeconds(62).toEpochMilli()));
        var listener = sockets.get(0);
        var socket = connections.get(0);
        for (var raw : List.of(closed.replace("1m","5m"),closed.replace("ETH","BTC"),
                closed.replace("\"1\"]","\"0\"]"), closed.replace("\"115\"","\"90\""),
                closed.replace(String.valueOf(now.minusSeconds(62).toEpochMilli()), String.valueOf(now.minusSeconds(2).toEpochMilli())),
                closed)) listener.onText(socket,raw,true);
        client.flushConfirmedCandles();
        assertTrue(events.isEmpty());
        org.junit.jupiter.api.Assertions.assertNull(store.snapshot(symbol));
        org.mockito.Mockito.verify(ledger).upsertCandles(org.mockito.ArgumentMatchers.eq(symbol),
                org.mockito.ArgumentMatchers.argThat(rows -> rows.size()==1 && rows.get(0).isConfirmed()
                    && rows.get(0).getSource().equals("SCOUT_WS")
                    && rows.get(0).getOpenTime().equals(now.minusSeconds(62))));
        client.setScoutCandleSymbols(Set.of());
        listener.onText(socket,closed,true);
        client.flushConfirmedCandles();
        org.mockito.Mockito.verifyNoMoreInteractions(ledger);
        org.mockito.Mockito.verify(socket).abort();
        client.stop();
    }

    @Test
    void rejectedScoutSubscriptionInvalidatesOnlyTheFailedSocketAndBacksOffEvenIfThereArePongs() {
        var now = Instant.parse("2026-12-22T07:01:02Z");
        var clock = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(clock.instant()).thenReturn(now);
        var props = new RealtimeProperties();
        props.ws().setEnabled(true);
        var store = new InMemoryMarketStateStore();
        var sockets = new ArrayList<java.net.http.WebSocket.Listener>();
        var connections = new ArrayList<java.net.http.WebSocket>();
        var ledger = org.mockito.Mockito.mock(com.example.quant.replay.MarketCandle1mService.class);
        var client = new OkxRealtimeMarketWebSocketClient(props,
                new TradingProperties(TradingMode.DEMO, false, 120, false), store, ledger,
                new ObjectMapper(), new SimpleMeterRegistry(), (uri, listener) -> {
                    var ws = org.mockito.Mockito.mock(java.net.http.WebSocket.class);
                    org.mockito.Mockito.when(ws.sendText(org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
                    sockets.add(listener);
                    connections.add(ws);
                    listener.onOpen(ws);
                    return CompletableFuture.completedFuture(ws);
                }, clock);
        client.setScoutCandleSymbols(Set.of("BTC-USDT-SWAP"));
        client.maintainConnections();
        var rejected = "{\"event\":\"error\",\"code\":\"60012\"}";
        sockets.get(0).onText(connections.get(0),rejected,true);
        sockets.get(0).onText(connections.get(0),"pong",true);
        org.mockito.Mockito.verify(connections.get(0)).abort();
        client.maintainConnections();
        assertEquals(1,sockets.size());
        org.mockito.Mockito.when(clock.instant()).thenReturn(now.plusSeconds(120));
        client.maintainConnections();
        assertEquals(2,sockets.size());
        org.mockito.Mockito.verify(connections.get(1)).sendText(org.mockito.ArgumentMatchers.argThat(
                s -> s.toString().contains("candle1m") && s.toString().contains("BTC-USDT-SWAP")),org.mockito.ArgumentMatchers.eq(true));
        sockets.get(0).onText(connections.get(0),rejected,true);
        org.mockito.Mockito.verify(connections.get(1),org.mockito.Mockito.never()).abort();
        org.mockito.Mockito.verifyNoInteractions(ledger);
        assertTrue(client.subscribedSymbols().isEmpty());
        client.stop();
    }

    @Test
    void scoutTradesDoNotChangeTradingQuotesOrNotifyTradingSubscribers() {
        Instant now = Instant.ofEpochMilli(1_700_000_005_000L);
        var store = new InMemoryMarketStateStore();
        var client = new OkxRealtimeMarketWebSocketClient(new RealtimeProperties(),
                new TradingProperties(TradingMode.DEMO, false, 120, false), store, null,
                new ObjectMapper(), new SimpleMeterRegistry(), (uri, listener) -> new CompletableFuture<>(),
                Clock.fixed(now, ZoneOffset.UTC));
        var events = new ArrayList<MarketEvent>();
        String symbol = "ETH-USDT-SWAP";
        client.subscribe("BTC-USDT-SWAP", events::add);
        client.setScoutSymbols(Set.of(symbol));
        String msg = """
            {"arg":{"channel":"trades","instId":"ETH-USDT-SWAP"},
             "data":[{"tradeId":"e1","side":"sell","px":"3000","sz":"4","ts":"1700000004950"}]}
            """;
        client.handleRawMessage("scout", msg);
        client.handleRawMessage("scout", msg);
        client.handleRawMessage("scout", msg.replace("e1",""));
        client.handleRawMessage("scout", msg.replace("e1","  "));
        assertEquals(1, client.scoutFlow(symbol, now).count());
        assertEquals(Set.of("BTC-USDT-SWAP"), client.subscribedSymbols());
        assertEquals(null, store.latestPriceAt(symbol, now));
        assertTrue(events.isEmpty());
        client.setScoutSymbols(Set.of());
        client.handleRawMessage("scout", msg);
        assertEquals(null, client.scoutFlow(symbol, now));
        client.handleRawMessage("public", msg.replace("ETH-USDT-SWAP","BTC-USDT-SWAP"));
        assertEquals(1, store.flowSnapshot("BTC-USDT-SWAP", now).count());
        assertEquals(null, client.scoutFlow("BTC-USDT-SWAP", now),
                "A private binding must never fill a public Scout gap");
        client.stop();
    }


    @Test
    void parsesPublicAndBusinessFramesUpdatesMemoryStateAndDropsMalformedOrOutOfOrder() {
        Instant fixedNow = Instant.ofEpochMilli(1_700_000_005_000L);
        Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RealtimeProperties props = new RealtimeProperties();
        TradingProperties trading = new TradingProperties(TradingMode.DEMO, false, 120, false);

        OkxRealtimeMarketWebSocketClient client = new OkxRealtimeMarketWebSocketClient(
                props, trading, store, null, new ObjectMapper(), registry,
                (uri, listener) -> new CompletableFuture<>(), clock);

        List<MarketEvent> received = new ArrayList<>();
        client.subscribe("BTC-USDT-SWAP", received::add);
        assertEquals(Set.of("BTC-USDT-SWAP"), client.subscribedSymbols());

        // 1. Valid books5 frame
        client.handleRawMessage("public", """
                {"arg":{"channel":"books5","instId":"BTC-USDT-SWAP"},
                 "data":[{"bids":[["50000","2"],["49999","3"]],"asks":[["50010","1"],["50020","2"]],"ts":"1700000004900"}]}
                """);
        // 2. Valid trade frame
        client.handleRawMessage("public", """
                {"arg":{"channel":"trades","instId":"BTC-USDT-SWAP"},
                 "data":[{"tradeId":"1","side":"buy","px":"50005","sz":"4","ts":"1700000004950"}]}
                """);
        // 3. Valid building 1m candle on business endpoint
        client.handleRawMessage("business", """
                {"arg":{"channel":"candle1m","instId":"BTC-USDT-SWAP"},
                 "data":[["1700000000000","49990","50020","49980","50008","120","0","0","0"]]}
                """);
        // 4. Out-of-order older book frame -> must be dropped
        client.handleRawMessage("public", """
                {"arg":{"channel":"books5","instId":"BTC-USDT-SWAP"},
                 "data":[{"bids":[["49000","1"]],"asks":[["49010","1"]],"ts":"1700000001000"}]}
                """);
        // 5. Inverted book (bid > ask) -> must be dropped
        client.handleRawMessage("public", """
                {"arg":{"channel":"books5","instId":"BTC-USDT-SWAP"},
                 "data":[{"bids":[["51000","1"]],"asks":[["50000","1"]],"ts":"1700000004999"}]}
                """);
        // 6. Malformed JSON -> must be dropped
        client.handleRawMessage("public", "{broken-json");

        client.handleRawMessage("public", """
                {"arg":{"channel":"mark-price","instId":"BTC-USDT-SWAP"},
                 "data":[{"instId":"BTC-USDT-SWAP","markPx":"49995","ts":"1700000004980"}]}
                """);
        assertEquals(new BigDecimal("49995"),store.favorableMarkSince("BTC-USDT-SWAP",Instant.EPOCH,true));
        assertEquals(4, received.size());
        InMemoryMarketStateStore.SymbolMarketView view = store.snapshot("BTC-USDT-SWAP");
        assertNotNull(view);
        assertEquals(0, new BigDecimal("50008").compareTo(view.lastPrice()));
        assertEquals(1, view.candles1m().size());
        assertEquals(Instant.ofEpochMilli(1_700_000_000_000L), view.candles1m().get(0).eventTime());
        assertEquals(fixedNow, view.candles1m().get(0).receivedAt());
        assertEquals(new BigDecimal("50005"), store.latestPriceAt("BTC-USDT-SWAP", fixedNow));
        assertEquals(null, store.latestPriceAt("BTC-USDT-SWAP", fixedNow.plusSeconds(5)));
        assertEquals(0, new BigDecimal("50000").compareTo(view.bestBid()));
        assertEquals(0, new BigDecimal("50010").compareTo(view.bestAsk()));
        assertTrue(view.spreadBps().compareTo(BigDecimal.ZERO) > 0);
        assertEquals(3.0, registry.get("quant.ws.messages.dropped").counter().count());
    }
}

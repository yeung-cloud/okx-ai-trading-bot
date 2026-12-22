package com.example.quant.realtime.ws;

import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TradingFeedTest {
    private static final Instant NOW = Instant.parse("2026-12-22T07:01:02Z");
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private final Clock clock = mock(Clock.class);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final List<ExecutionPulse.Trigger> events = new ArrayList<>();
    private final List<WebSocket.Listener> listeners = new ArrayList<>();
    private final List<WebSocket> sockets = new ArrayList<>();
    private final InMemoryMarketStateStore store = new InMemoryMarketStateStore(() -> clock.instant());
    private final OkxRealtimeMarketWebSocketClient client;
    private final OkxMarketService market = mock(OkxMarketService.class);

    TradingFeedTest() {
        when(clock.instant()).thenReturn(NOW);
        var settings = new RealtimeProperties();
        settings.ws().setEnabled(true);
        client = new OkxRealtimeMarketWebSocketClient(settings,new TradingProperties(TradingMode.DEMO,false,120,false),
                store,null,new ObjectMapper(),new SimpleMeterRegistry(),(uri,listener) -> {
                    var ws = mock(WebSocket.class);
                    when(ws.sendText(any(),eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
                    sockets.add(ws);
                    listeners.add(listener);
                    listener.onOpen(ws);
                    return CompletableFuture.completedFuture(ws);
                },clock);
        pulse.subscribe(events::add);
        client.configureTrading(pulse,market);
    }

    @AfterEach void stop() { client.stop(); }

    private void frame(int socket, String body) {
        listeners.get(socket).onText(sockets.get(socket),body.replace("TIME",String.valueOf(clock.instant().toEpochMilli())),true);
    }
    private void start() {
        client.onBindingsChanged(Set.of(SYMBOL));
        client.maintainConnections();
        assertThat(sockets).hasSize(2);
    }
    private void ack(int socket,String channel) {
        frame(socket,"{\"event\":\"subscribe\",\"arg\":{\"channel\":\"" + channel + "\",\"instId\":\"" + SYMBOL + "\"}}");
    }
    private void publicReady(int index) {
        for (String channel : List.of("books5","trades","tickers","mark-price")) ack(index,channel);
        frame(index,"""
                {"arg":{"channel":"mark-price","instId":"ETH-USDT-SWAP"},
                 "data":[{"instId":"ETH-USDT-SWAP","ts":"TIME","markPx":"100"}]}
                """);
        frame(index,"""
                {"arg":{"channel":"tickers","instId":"ETH-USDT-SWAP"},
                 "data":[{"instId":"ETH-USDT-SWAP","ts":"TIME","last":"100"}]}
                """);
    }
    private void book(int index,long previous,long sequence) {
        frame(index,"""
                {"arg":{"channel":"books5","instId":"ETH-USDT-SWAP"},
                 "data":[{"ts":"TIME","bids":[["99","1"]],"asks":[["101","1"]],"prevSeqId":%d,"seqId":%d}]}
                """.formatted(previous,sequence));
    }
    private void bar(int ago) {
        frame(1,"""
                {"arg":{"channel":"candle1m","instId":"ETH-USDT-SWAP"},
                 "data":[["%d","99","105","95","100","5","0","0","1"]]}
                """.formatted(NOW.minusSeconds(2L + 60L * ago).toEpochMilli()));
    }

    private void fullBook(int socket,String symbol,String action,com.fasterxml.jackson.databind.node.ObjectNode row) {
        frame(socket,"{\"arg\":{\"channel\":\"books\",\"instId\":\"" + symbol +
                "\"},\"action\":\"" + action + "\",\"data\":[" + row + "]}");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void scanDepthDetectsOneMissingInstrumentEvenWhenTheSocketStillAnswersPings(boolean snapshot) {
        client.prepareScanBooks(List.of(SYMBOL,"BTC-USDT-SWAP"));
        client.maintainConnections();
        ack(0,"books");
        frame(0,"{\"event\":\"subscribe\",\"arg\":{\"channel\":\"books\",\"instId\":\"BTC-USDT-SWAP\"}}");
        if (snapshot) fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(400,3,NOW));
        when(clock.instant()).thenReturn(NOW.plusSeconds(snapshot ? 76 : 11));
        fullBook(0,"BTC-USDT-SWAP","snapshot",ScanOrderBookTest.snapshot(400,5,clock.instant()));
        frame(0,"pong");
        client.maintainConnections();
        verify(sockets.get(0)).abort();
        assertThat(client.scanBook("BTC-USDT-SWAP")).isNull();
        assertThat(events).isEmpty();
    }

    @Test void scanDepthDoesNotStartOrWarmTradingAndRequiresAckSnapshotFreshnessAndContinuity() {
        client.prepareScanBooks(List.of(SYMBOL));
        assertThat(sockets).isEmpty();
        client.maintainConnections();
        assertThat(sockets).hasSize(1);
        verify(sockets.get(0)).sendText(argThat(s -> s.toString().contains("\"channel\":\"books\"")),eq(true));
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(400,7,NOW));
        assertThat(client.scanBook(SYMBOL)).isNull();
        ack(0,"books");
        assertThat(client.scanBook(SYMBOL)).isNull();
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(400,8,NOW));
        assertThat(client.scanBook(SYMBOL).bids()).hasSize(50);
        assertThat(client.subscribedSymbols()).isEmpty();
        assertThat(client.prefilterBook(SYMBOL)).isNull();
        assertThat(client.tradingStatus()).isEqualTo("IDLE");
        assertThat(events).isEmpty();
        when(clock.instant()).thenReturn(NOW.plusMillis(251));
        assertThat(client.scanBook(SYMBOL)).isNull();
        var update = ScanOrderBookTest.row(8,14,clock.instant());
        ScanOrderBookTest.change(update,"bids",9999,402);
        fullBook(0,SYMBOL,"update",update);
        assertThat(client.scanBook(SYMBOL).bids().get(0).size()).isEqualByComparingTo("402");
        fullBook(0,SYMBOL,"update",ScanOrderBookTest.row(15,16,clock.instant()));
        assertThat(client.scanBook(SYMBOL)).isNull();
        verify(sockets.get(0)).abort();
        assertThat(pulse.trusted(SYMBOL)).isTrue();
        when(clock.instant()).thenReturn(NOW.plusSeconds(15));
        client.maintainConnections();
        assertThat(sockets).hasSize(2);
        ack(1,"books");
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(400,17,clock.instant()));
        assertThat(client.scanBook(SYMBOL)).isNull();
        fullBook(1,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(50,15,clock.instant()));
        assertThat(client.scanBook(SYMBOL)).isNotNull();
        listeners.get(1).onClose(sockets.get(1),1000,"stop");
        assertThat(client.scanBook(SYMBOL)).isNull();
        assertThat(events).isEmpty();
    }

    @Test void publicDepthUsesTwoStaggeredSubscriptionsOfTwentyAndDropsDepartedCandidates() throws Exception {
        List<String> ids = new ArrayList<>();
        ids.add(SYMBOL);
        ids.addAll(List.of("BTC-USD-SWAP","ETH-USDT","ETH-USDT-SWAP","FAIL\"",""));
        for (int i=1;i<=200;i++) ids.add("FIX"+i+"-USDT-SWAP");
        client.prepareScanBooks(ids);
        client.maintainConnections();
        assertThat(sockets).hasSize(1);
        when(clock.instant()).thenReturn(NOW.plusMillis(1200));
        client.maintainConnections();
        assertThat(sockets).hasSize(2);
        Set<String> all = new java.util.HashSet<>();
        for (int i=0; i<2; i++) {
            var captured = org.mockito.ArgumentCaptor.forClass(CharSequence.class);
            verify(sockets.get(i)).sendText(captured.capture(),eq(true));
            var args = new ObjectMapper().readTree(captured.getValue().toString()).get("args");
            assertThat(args.size()).isEqualTo(20);
            args.forEach(a -> all.add(a.get("instId").textValue()));
        }
        assertThat(all).hasSize(40).contains(SYMBOL,"FIX39-USDT-SWAP").doesNotContain("FIX40-USDT-SWAP");
        ack(0,"books");
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(100,9,clock.instant()));
        assertThat(client.scanBook(SYMBOL)).isNotNull();
        client.prepareScanBooks(List.of("BTC-USDT-SWAP"));
        assertThat(client.scanBook(SYMBOL)).isNull();
        client.prepareScanBooks(List.of());
        client.maintainConnections();
        for (var ws:sockets) verify(ws).abort();
    }

    @Test void depthRecoveryNeverEasesAnExistingTradingGapOrPublishesAnUnverifiedCandidate() {
        start();
        client.prepareScanBooks(List.of(SYMBOL));
        client.maintainConnections();
        assertThat(sockets).hasSize(3);
        ack(2,"books");
        fullBook(2,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(100,9,NOW));
        assertThat(client.scanBook(SYMBOL)).isNull();
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        assertThat(events).isEmpty();
        frame(2,"{");
        verify(sockets.get(2)).abort();
        verify(sockets.get(0),never()).abort();
        verify(sockets.get(1),never()).abort();
    }

    @Test void depthStopsWhenNoFurtherScanRequestsArriveAndStaleCallbacksCannotRestoreIt() {
        client.prepareScanBooks(List.of(SYMBOL));
        client.maintainConnections();
        ack(0,"books");
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(100,9,NOW));
        assertThat(client.scanBook(SYMBOL)).isNotNull();
        when(clock.instant()).thenReturn(NOW.plusSeconds(601));
        client.maintainConnections();
        verify(sockets.get(0)).abort();
        fullBook(0,SYMBOL,"snapshot",ScanOrderBookTest.snapshot(100,10,clock.instant()));
        assertThat(client.scanBook(SYMBOL)).isNull();
    }

    @Test void prefilterRequiresAnAcknowledgedCurrentTradingBookAndDropsItOnAnyGap() {
        start();
        publicReady(0);
        book(0,-1,8);
        assertThat(client.prefilterBook(SYMBOL)).isNull();
        ack(1,"candle1m");
        for (int ago = 5; ago >= 1; ago--) bar(ago);
        book(0,8,9);
        assertThat(client.prefilterBook(SYMBOL).eventTime()).isEqualTo(NOW);
        assertThat(client.prefilterBook("OTHER-USDT-SWAP")).isNull();
        when(clock.instant()).thenReturn(NOW.plusMillis(251));
        assertThat(client.prefilterBook(SYMBOL)).isNull();
        book(0,9,10);
        assertThat(client.prefilterBook(SYMBOL)).isNotNull();
        book(0,12,13);
        assertThat(client.prefilterBook(SYMBOL)).isNull();
        book(0,13,14);
        assertThat(client.prefilterBook(SYMBOL)).isNotNull();
        listeners.get(0).onClose(sockets.get(0),1001,"test");
        assertThat(client.prefilterBook(SYMBOL)).isNull();
    }

    @Test void tradingRejectionDisablesOnlyItsEndpointAndPongsCannotHideMissingAcknowledgements() {
        start();
        frame(0,"{\"event\":\"error\",\"code\":\"60012\"}");
        verify(sockets.get(0)).abort();
        verify(sockets.get(1),never()).abort();
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        when(clock.instant()).thenReturn(NOW.plusSeconds(20));
        frame(1,"pong");
        client.maintainConnections();
        verify(sockets.get(1)).abort();
        assertThat(pulse.trusted(SYMBOL)).isFalse();
    }

    @Test void healthRequiresBothFeedsAndFreshDataAndASequenceBreakNeverSuppressesProtection() {
        assertThat(client.tradingStatus()).isEqualTo("IDLE");
        start();
        assertThat(client.tradingStatus()).isEqualTo("DEGRADED");
        publicReady(0);
        book(0,-1,2);
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        ack(1,"candle1m");
        for (int ago = 5; ago >= 1; ago--) bar(ago);
        assertThat(pulse.trusted(SYMBOL)).isTrue();
        assertThat(client.tradingStatus()).isEqualTo("CONNECTED");
        int count = events.size();
        book(0,4,5);
        assertThat(client.tradingStatus()).isEqualTo("DEGRADED");
        assertThat(events).hasSize(count + 1);
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        book(0,2,3);
        assertThat(events).hasSize(count + 1);
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        book(0,5,6);
        assertThat(pulse.trusted(SYMBOL)).isTrue();
        listeners.get(0).onClose(sockets.get(0),1006,"lost");
        assertThat(client.tradingStatus()).isEqualTo("DISCONNECTED");
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        bar(1);
        assertThat(pulse.trusted(SYMBOL)).isFalse();
        when(clock.instant()).thenReturn(NOW.plusSeconds(3));
        client.maintainConnections();
        publicReady(2);
        book(2,-1,19);
        assertThat(pulse.trusted(SYMBOL)).isTrue();
        when(clock.instant()).thenReturn(NOW.plusSeconds(14));
        frame(2,"pong");
        client.maintainConnections();
        assertThat(pulse.trusted(SYMBOL)).isFalse();
    }

    @Test void missingMinuteMergesHistoryAtReceiptWithoutTradingSignalsOrLivePrice() throws Exception {
        var unblock = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        when(market.candles(eq(SYMBOL),eq("1m"),anyInt(),any())).thenAnswer(invocation -> {
            thread.set(Thread.currentThread());
            started.countDown();
            if (!unblock.await(5,TimeUnit.SECONDS)) throw new IllegalStateException();
            return java.util.stream.IntStream.rangeClosed(1,5).mapToObj(i -> new ContractCandle(
                    NOW.minusSeconds(60L * i + 2),BigDecimal.TEN,BigDecimal.TEN,BigDecimal.TEN,
                    BigDecimal.TEN,BigDecimal.ONE)).toList();
        });
        start();
        ack(1,"candle1m");
        assertThat(started.await(3,TimeUnit.SECONDS)).isTrue();
        var after = NOW.plusSeconds(1);
        when(clock.instant()).thenReturn(after);
        unblock.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (store.contiguousMinutes(SYMBOL,after) < 5 && System.nanoTime() < until) Thread.sleep(5);
        assertThat(thread.get()).isNotSameAs(Thread.currentThread());
        assertThat(store.contiguousMinutes(SYMBOL,after)).isEqualTo(5);
        assertThat(store.contiguousMinutes(SYMBOL,NOW)).isZero();
        assertThat(events).isEmpty();
        assertThat(store.latestPriceAt(SYMBOL,after)).isNull();
        assertThat(pulse.trusted(SYMBOL)).isFalse();
    }

    @Test void preserveDistinctBreakoutAndReversalButDropDuplicateTradeAndFutureOrWrongIdentity() {
        start();
        ack(0,"trades");
        var trades = """
                {"arg":{"channel":"trades","instId":"ETH-USDT-SWAP"},"data":[
                {"ts":"TIME","price":0,"tradeId":"1","side":"buy","px":"110","sz":"1"},
                {"ts":"TIME","tradeId":"2","side":"sell","px":"99","sz":"1"}]}
                """;
        frame(0,trades);
        frame(0,trades);
        frame(0,trades.replace("TIME","9999999999999").replace("tradeId\":\"","tradeId\":\"3"));
        frame(0,trades.replace("tradeId\":\"","instId\":\"BTC-USDT-SWAP\",\"tradeId\":\"4"));
        assertThat(events).extracting(t -> ((com.example.quant.realtime.event.MarketEvent.TradeEvent)t.event()).price())
                .containsExactly(new BigDecimal("110"),new BigDecimal("99"));
        assertThat(events.get(0).receivedNanos()).isEqualTo(events.get(1).receivedNanos());
    }

    @Test void measureReceiptToLocalHandoffAndIncrementalDecisionFeaturesOnABusyMinute() {
        start();
        publicReady(0);
        book(0,-1,1);
        ack(1,"candle1m");
        for (int ago = 5; ago >= 1; ago--) bar(ago);
        var processing = new ArrayList<Long>();
        var handoff = new ArrayList<Long>();
        var features = new ArrayList<Long>();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void measure(String phase, long nanos) {
                if ("market_processing".equals(phase)) processing.add(nanos);
            }
        });
        pulse.subscribe(trigger -> {
            handoff.add(System.nanoTime() - trigger.receivedNanos());
            long started = System.nanoTime();
            var view = store.decisionSnapshot(SYMBOL,NOW);
            features.add(System.nanoTime() - started);
            assertThat(view.buyTradeVolume60s()).isEqualByComparingTo(BigDecimal.valueOf(features.size()));
        });
        int warmup = 500, samples = 3000;
        for (int i = 0; i < samples + warmup; i++) frame(0,"""
                {"arg":{"channel":"trades","instId":"ETH-USDT-SWAP"},
                 "data":[{"ts":"TIME","tradeId":"%d","side":"buy","px":"100","sz":"1"}]}
                """.formatted(i));
        for (var bucket : List.of(processing,handoff,features)) assertThat(bucket).hasSize(samples + warmup);
        long processing95 = p95(processing,warmup), handoff95 = p95(handoff,warmup), features95 = p95(features,warmup);
        System.out.printf("Trading WS local sample count=%d p95_ns processing=%d handoff=%d snapshot=%d%n",
                samples,processing95,handoff95,features95);
        assertThat(handoff95).isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(20));
        assertThat(features95).isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(10));
    }

    private static long p95(List<Long> samples,int warmup) {
        long[] times = samples.stream().skip(warmup).mapToLong(Long::longValue).sorted().toArray();
        return times[(int)Math.ceil(times.length * 0.95)-1];
    }
}

package com.example.quant.agent.market;

import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.filter.OrderBookPrefilter;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DeepPrefilterTest {
    static final String SYMBOL = "ETH-USDT-SWAP";
    static final Instant AT = Instant.parse("2026-12-22T07:01:02Z");
    final OkxRealtimeMarketWebSocketClient ws = mock(OkxRealtimeMarketWebSocketClient.class);
    final OkxInstrumentRulesProvider specs = mock(OkxInstrumentRulesProvider.class);
    final OkxRestClient rest = mock(OkxRestClient.class);
    final AtomicInteger direct = new AtomicInteger();
    final AgentProperties settings = new AgentProperties();
    final OrderBookLiquidityService quotes = new OrderBookLiquidityService(rest,settings,specs);
    final ExecutionPulse pulse = new ExecutionPulse();

    @SuppressWarnings("unchecked")
    DeepPrefilterTest() {
        var source = (ObjectProvider<OkxRealtimeMarketWebSocketClient>) mock(ObjectProvider.class);
        when(source.getIfAvailable()).thenReturn(ws);
        quotes.tradingSource(source,pulse);
    }

    BookEvent full(String currency,String amount,int spread) {
        var rules = new OkxInstrumentRules(SYMBOL,BigDecimal.ONE,currency,BigDecimal.ONE,BigDecimal.ONE,
                new BigDecimal(".0001"));
        when(specs.rules(SYMBOL)).thenReturn(rules);
        when(specs.cachedRules(SYMBOL)).thenReturn(rules);
        Function<Integer,List<BookLevel>> side = sign -> {
            List<BookLevel> result = new ArrayList<>();
            for (int i=0;i<50;i++) result.add(new BookLevel(
                    BigDecimal.valueOf(1_000_000 + sign*(spread + i),4),new BigDecimal(amount)));
            return List.copyOf(result);
        };
        var book = new BookEvent(SYMBOL,side.apply(-1),side.apply(1),null,AT,AT);
        Function<List<BookLevel>,List<List<String>>> wire = levels -> levels.stream().map(l ->
            List.of(l.price().toPlainString(),l.size().toPlainString(),"0","1")).toList();
        var remote = new ObjectMapper().valueToTree(Map.of("data",List.of(Map.of(
                "ts",AT.toEpochMilli(),"bids",wire.apply(book.bids()),"asks",wire.apply(book.asks())))));
        when(rest.publicGet(startsWith("/api/v5/market/books?instId="+SYMBOL+"&sz=50"),any()))
                .thenAnswer(call -> { direct.incrementAndGet(); return remote; });
        when(rest.publicGet("/api/v5/market/books?instId="+SYMBOL+"&sz=50"))
                .thenAnswer(call -> { direct.incrementAndGet(); return remote; });
        return book;
    }

    @ParameterizedTest
    @CsvSource({"ETH,200,1","ETH,0.5,1","ETH,200,700","USDT,5000,1","USDT,2,1"})
    void depthInsideAFiftyRowBandMatchesTheExactRestResultWithoutWarmingTheApprovalPath(
            String currency,String amount,int spread) {
        var book = full(currency,amount,spread);
        when(ws.prefilterBook(SYMBOL)).thenReturn(new BookEvent(SYMBOL,book.bids().subList(0,5),
                book.asks().subList(0,5),null,AT,AT));
        when(ws.scanBook(SYMBOL)).thenReturn(book);
        var screened = BookPrefilterParityTest.run(new OrderBookPrefilter(quotes),1);
        assertThat(direct).hasValue(0);
        verify(ws).prepareScanBooks(List.of(SYMBOL));
        var fresh = quotes.snapshot(SYMBOL);
        assertThat(direct).hasValue(1);
        assertThat(screened.books().get(SYMBOL)).isEqualTo(fresh);
        assertThat(screened.passed().size()).isEqualTo(fresh.tradable()?1:0);
    }

    @ParameterizedTest
    @ValueSource(strings={"gap","removed","replaced","sparse","mixedInstrument","negative","crossed","rules","revision","missing"})
    void whenAFullObservationCannotBeProvedRequireARestRead(String fault) {
        var book = full("ETH","200",1);
        var broken = new ArrayList<>(book.bids());
        switch (fault) {
            case "removed" -> when(ws.scanBook(SYMBOL)).thenReturn(book,(BookEvent)null);
            case "replaced" -> when(ws.scanBook(SYMBOL)).thenReturn(book,
                    new BookEvent(SYMBOL,book.bids(),book.asks(),null,AT,AT.plusMillis(1)));
            case "sparse" -> when(ws.scanBook(SYMBOL)).thenReturn(new BookEvent(SYMBOL,book.bids().subList(0,49),
                    book.asks(),null,AT,AT));
            case "mixedInstrument" -> when(ws.scanBook(SYMBOL)).thenReturn(new BookEvent("BTC-USDT-SWAP",book.bids(),
                    book.asks(),null,AT,AT));
            case "negative", "crossed" -> {
                if (fault.equals("negative")) broken.set(10,new BookLevel(BigDecimal.ONE,BigDecimal.ONE.negate()));
                else broken.set(0,book.asks().get(0));
                when(ws.scanBook(SYMBOL)).thenReturn(new BookEvent(SYMBOL,broken,book.asks(),null,AT,AT));
            }
            case "rules" -> {
                when(ws.scanBook(SYMBOL)).thenReturn(book);
                when(specs.cachedRules(SYMBOL)).thenReturn(null);
            }
            case "revision" -> {
                when(ws.scanBook(SYMBOL)).thenReturn(book);
                var first = specs.rules(SYMBOL);
                when(specs.cachedRules(SYMBOL)).thenReturn(first,(OkxInstrumentRules)null);
            }
            case "missing" -> when(ws.scanBook(SYMBOL)).thenReturn(
                    new BookEvent(SYMBOL,book.bids(),book.asks(),null,null,null));
            case "gap" -> when(ws.scanBook(SYMBOL)).thenThrow(new IllegalStateException("connection lost"));
        }
        var screened = BookPrefilterParityTest.run(new OrderBookPrefilter(quotes),1);
        assertThat(direct).hasValue(1);
        assertThat(screened.books().get(SYMBOL)).isEqualTo(quotes.snapshot(SYMBOL));
    }

    @Test void aBrokenSubscriptionHintNeverPreventsOrSkipsTheRestScreen() {
        full("ETH","200",1);
        doThrow(new IllegalStateException("stopped")).when(ws).prepareScanBooks(any());
        var screened = BookPrefilterParityTest.run(new OrderBookPrefilter(quotes),1);
        assertThat(direct).hasValue(1);
        assertThat(screened.passed()).hasSize(1);
    }
}

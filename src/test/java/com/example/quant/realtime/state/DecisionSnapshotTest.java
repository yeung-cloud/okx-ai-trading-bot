package com.example.quant.realtime.state;

import com.example.quant.realtime.event.MarketEvent.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class DecisionSnapshotTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant AT = Instant.parse("2026-01-01T00:01:00Z");
    private final InMemoryMarketStateStore store = new InMemoryMarketStateStore(() -> AT);

    private static BookEvent book(int size, Instant at) {
        return new BookEvent(SYMBOL, List.of(new BookLevel(BigDecimal.TEN, BigDecimal.valueOf(size))),
                List.of(new BookLevel(BigDecimal.valueOf(11), BigDecimal.ONE)), null, AT, at);
    }
    private static CandleEvent candle(int price, boolean confirmed, Instant open, Instant received) {
        var p = BigDecimal.valueOf(price);
        return new CandleEvent(SYMBOL, "1m", open, p, p, p, p, BigDecimal.TEN, confirmed, received, received);
    }
    private static TradeEvent trade(String id, String side, long size, Instant at) {
        return new TradeEvent(SYMBOL, id, side, BigDecimal.valueOf(12), BigDecimal.valueOf(size), AT, at);
    }

    @Test void closedViewCannotSeeDelayedCorrectionsOrAdvanceTheSharedWindow() {
        store.accept(candle(10, true, AT.minusSeconds(60), AT));
        store.accept(new TickEvent(SYMBOL, BigDecimal.TEN, null, null, null, AT, AT));
        store.accept(book(2, AT));
        store.accept(trade("a", "buy", 2, AT));
        var before = store.decisionSnapshot(SYMBOL, AT);
        assertThat(before.candles1m()).hasSize(1);
        assertThat(before.lastPrice()).isEqualByComparingTo("12");
        assertThat(before.top5BidDepthUsdt()).isEqualByComparingTo("20");
        var late = AT.plusMillis(1);
        store.accept(candle(999, true, AT.minusSeconds(60), late));
        store.accept(candle(991, false, AT, late));
        store.accept(new TickEvent(SYMBOL, BigDecimal.ONE, null, null, null, AT, late));
        store.accept(book(200, late));
        store.accept(trade("b", "sell", 3000, late));
        assertThat(store.decisionSnapshot(SYMBOL, AT.plusSeconds(70)).buyTradeVolume60s()).isZero();
        assertThat(store.decisionSnapshot(SYMBOL, AT)).isEqualTo(before);
        var after = store.decisionSnapshot(SYMBOL, late);
        assertThat(after.candles1m()).extracting(CandleEvent::close).containsExactly(BigDecimal.valueOf(999));
        assertThat(after.top5BidDepthUsdt()).isEqualByComparingTo("2000");
        assertThat(after.sellTradeVolume60s()).isEqualByComparingTo("3000");
    }

    @Test void lateHistoryFillsOnlyGapsPreservesReceiptBoundariesAndNeverBecomesAnExecutableQuote() {
        var first = AT.minusSeconds(180);
        var missing = AT.minusSeconds(120);
        store.accept(candle(10,true,first,AT.minusSeconds(120)));
        store.accept(candle(12,true,AT.minusSeconds(60),AT));
        store.accept(candle(18,false,AT,AT.plusSeconds(1)));
        var before = store.decisionSnapshot(SYMBOL,AT.plusSeconds(1));
        var arrived = AT.plusSeconds(2);
        assertThat(store.mergeConfirmedHistory(SYMBOL, List.of(candle(11,true,missing,arrived),
                candle(777,true,AT.minusSeconds(60),arrived),candle(55,true,AT,arrived)),arrived)).isOne();
        assertThat(store.decisionSnapshot(SYMBOL,AT.plusSeconds(1))).isEqualTo(before);
        assertThat(store.decisionSnapshot(SYMBOL,arrived).candles1m()).extracting(CandleEvent::close)
                .containsExactly(BigDecimal.TEN,BigDecimal.valueOf(11),BigDecimal.valueOf(12));
        assertThat(store.latestPriceAt(SYMBOL,arrived)).isEqualByComparingTo("12");
        assertThat(store.snapshot(SYMBOL).lastPrice()).isEqualByComparingTo("18");
        var cold = new InMemoryMarketStateStore(() -> AT);
        cold.mergeConfirmedHistory(SYMBOL,List.of(candle(123,true,AT.minusSeconds(60),AT)),AT);
        assertThat(cold.latestPriceAt(SYMBOL,AT)).isNull();
        assertThat(cold.decisionSnapshot(SYMBOL,AT).lastPrice()).isNull();
    }

    @Test void tradeIdDeduplicationAndUnknownSidesCannotPolluteCvd() {
        assertThat(store.accept(trade("a", "buy", 3, AT))).isTrue();
        assertThat(store.accept(trade("a", "buy", 3, AT))).isFalse();
        assertThat(store.accept(trade("b", "unknown", 91, AT))).isFalse();
        store.accept(trade("c", "sell", 7, AT));
        var flow = store.flowSnapshot(SYMBOL, AT);
        assertThat(flow.count()).isEqualTo(2);
        assertThat(flow.largestContracts()).isEqualByComparingTo("7");
        assertThat(flow.deltaContracts()).isEqualByComparingTo("-4");
        assertThat(store.flowSnapshot(SYMBOL, AT.plusSeconds(61)).count()).isZero();
        assertThat(store.snapshot(SYMBOL).sellTradeVolume60s()).isEqualByComparingTo("7");
    }

    @Test void lateOlderTradeOrCandleCannotReplaceNewerQuoteAndStaleQuotesExpire() {
        var quoteAt = AT.plusSeconds(5);
        store.accept(new TickEvent(SYMBOL, BigDecimal.TEN, null, null, null, quoteAt, quoteAt));
        store.accept(trade("old", "sell", 1, quoteAt.plusMillis(1)));
        store.accept(candle(111, true, AT.minusSeconds(60), quoteAt.plusMillis(2)));
        assertThat(store.latestPriceAt(SYMBOL, quoteAt.plusSeconds(1))).isEqualByComparingTo("10");
        assertThat(store.latestPriceAt(SYMBOL, quoteAt.plusSeconds(5))).isEqualByComparingTo("10");
        assertThat(store.latestPriceAt(SYMBOL, quoteAt.plusSeconds(5).plusMillis(1))).isNull();
        assertThat(store.latestPriceAt(SYMBOL, quoteAt.plusSeconds(360))).isNull();
    }

    @Test void protectionUsesTheKnownIntrabarPriceWithoutChangingTheClosedSignal() {
        store.accept(candle(110, true, AT.minusSeconds(60), AT));
        // 此模拟数据源额外提供盘中价格的独立源时间。只有本地接收时间的帧另测。
        var partial = candle(91, false, AT, AT.plusMillis(1));
        store.accept(new CandleEvent(SYMBOL, "1m", AT, partial.open(), partial.high(), partial.low(),
                partial.close(), partial.volume(), false, AT.plusNanos(900_000), partial.receivedAt()));
        store.accept(candle(130, false, AT, AT.plusSeconds(1)));
        var asOf = AT.plusMillis(2);
        assertThat(store.latestPriceAt(SYMBOL, asOf)).isEqualByComparingTo("91");
        assertThat(store.decisionSnapshot(SYMBOL, asOf).lastPrice()).isEqualByComparingTo("110");
        assertThat(store.latestPriceAt(SYMBOL, AT.minusSeconds(1))).isNull();
    }


    @Test void localArrivalOfPartialBarCannotSupersedeAnExchangeTickOrRefreshIt() {
        Instant tick = AT.plusSeconds(20);
        store.accept(new TickEvent(SYMBOL, BigDecimal.TEN, null, null, null, tick, tick));
        store.accept(candle(111, false, AT, tick.plusSeconds(1)));
        assertThat(store.latestPriceAt(SYMBOL, tick.plusSeconds(1))).isEqualByComparingTo("10");
        assertThat(store.latestPriceAt(SYMBOL, tick.plusSeconds(6))).isNull();
    }

    @Test void delayedFinalBarKeepsItsCloseTimeForEntryPriceAge() {
        Instant tick = AT.plusSeconds(20);
        store.accept(new TickEvent(SYMBOL, BigDecimal.TEN, null, null, null, tick, tick));
        store.accept(candle(111, true, AT.minusSeconds(60), tick.plusSeconds(1)));
        var decision = store.decisionSnapshot(SYMBOL, tick.plusSeconds(1));
        assertThat(decision.lastPrice()).isEqualByComparingTo("10");
        assertThat(decision.lastUpdateAt()).isEqualTo(tick);
        assertThat(decision.candles1m()).extracting(CandleEvent::close).containsExactly(BigDecimal.valueOf(111));
    }


    @Test void anEquallyTimedFinalCandleCannotReplaceADirectExchangePrice() {
        store.accept(new TickEvent(SYMBOL, BigDecimal.TEN, null, null, null, AT, AT));
        store.accept(candle(111, true, AT.minusSeconds(60), AT.plusMillis(1)));
        assertThat(store.latestPriceAt(SYMBOL, AT.plusSeconds(1))).isEqualByComparingTo("10");
        assertThat(store.decisionSnapshot(SYMBOL, AT.plusSeconds(1)).lastPrice()).isEqualByComparingTo("10");
    }
}

package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static com.example.quant.config.TradingMode.DEMO;
import static com.example.quant.config.TradingMode.LIVE;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PreTradeRiskSnapshotsTest {
    private static final String BTC = "BTC-USDT-SWAP";
    private static final Instant T = Instant.parse("2026-12-22T04:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final PrivateAccountSnapshots streams = new PrivateAccountSnapshots(pulse);
    private final PreTradeRiskSnapshots cache = new PreTradeRiskSnapshots(pulse,streams,DEMO,clock);
    private final ObjectMapper json = new ObjectMapper();

    PreTradeRiskSnapshotsTest() {
        when(clock.instant()).thenReturn(T);
        pulse.subscribe(cache::onPulse);
    }

    private PreTradeRiskSnapshots.View view() {
        return AuthUserContext.callAs("alice", () -> cache.snapshot("alice", DEMO, BTC));
    }

    private void balance(PrivateAccountSnapshots.Feed stream, Instant at, String amount) {
        var rows = json.createArrayNode();
        rows.addObject().put("uTime",at.toEpochMilli()).putArray("details").addObject()
                .put("ccy","USDT").put("availBal",amount).put("availEq","99.1").put("eq","222.5");
        stream.receive("account",rows,at);
    }

    @Test void changesInvalidateImmediatelyAndNoVersionOrEnvironmentCanBorrowAProjection() {
        var f = streams.begin("alice",DEMO,clock);
        balance(f,T,"81.23");
        cache.drain();
        assertThat(view().status()).isEqualTo("DIRTY");
        f.reconciled(f.version(),true);
        var before = view();
        assertThat(before.status()).isEqualTo("OBSERVED");
        assertThat(before.account().usdtAvailable()).isEqualByComparingTo("81.23");
        assertThat(before.account().usdtEquity()).isEqualByComparingTo("222.5");
        assertThat(before.verified()).isNull();
        assertThat(cache.snapshot("alice",DEMO,BTC).account()).isNull();
        AuthUserContext.runAs("bob", () -> assertThat(cache.snapshot("alice",DEMO,BTC).account()).isNull());
        AuthUserContext.runAs("alice", () -> assertThat(cache.snapshot("alice",LIVE,BTC).account()).isNull());
        balance(f,T,"110");
        f.reconciled(f.version(),true);
        assertThat(view().account()).isNull();
        cache.drain();
        var changed = view();
        assertThat(changed.account().usdtAvailable()).isEqualByComparingTo("99.1");
        assertThat(before.account().version()).isLessThan(changed.account().version());
        var replacement = streams.begin("alice",DEMO,clock);
        assertThat(view().account()).isNull();
        balance(replacement,T,"50");
        replacement.reconciled(replacement.version(),true);
        cache.drain();
        assertThat(view().account().generation()).isGreaterThan(changed.account().generation());
        replacement.disconnect();
        assertThat(view().account()).isNull();
    }

    @Test void quantitiesPreserveNetDirectionPartialRemaindersAndNeverRecountTheSameFill() throws Exception {
        var f = streams.begin("alice",DEMO,clock);
        var position = json.readTree("""
                [{"instId":"BTC-USDT-SWAP","posSide":"net","mgnMode":"isolated","pos":"-2","uTime":"NOW"}]
                """.replace("NOW",String.valueOf(T.toEpochMilli())));
        var order = json.readTree("""
                [{"instId":"BTC-USDT-SWAP","posSide":"net","side":"sell","ordId":"i","tradeId":"1",
                  "state":"partially_filled","sz":"5","accFillSz":"2","fillSz":"2","uTime":"NOW"}]
                """.replace("NOW",String.valueOf(T.toEpochMilli())));
        f.receive("positions",position,T);
        f.receive("orders",order,T);
        f.receive("orders",order,T);
        f.reconciled(f.version(),true);
        cache.drain();
        var view = view().account();
        var sell = new AccountDayRisk.Position(BTC,"sell");
        assertThat(view.held().get(sell)).isEqualByComparingTo("2");
        assertThat(view.working().get(sell)).isEqualByComparingTo("3");
        assertThat(view.observedFills()).isOne();
        assertThat(view.usdtAvailable()).isNull();
        assertThatThrownBy(() -> view.held().clear()).isInstanceOf(UnsupportedOperationException.class);
        ((com.fasterxml.jackson.databind.node.ObjectNode) order.get(0)).put("state","canceled");
        f.receive("orders",order,T);
        f.reconciled(f.version(),true);
        cache.drain();
        assertThat(view().account().working()).isEmpty();
        assertThat(view().account().held()).containsKey(sell);
        when(clock.instant()).thenReturn(T.plusSeconds(31));
        assertThat(view().status()).isEqualTo("STALE");
        assertThat(view().account()).isNull();
    }

    @Test void newBalanceCannotRejuvenateAnExpiredOpenPosition() throws Exception {
        var f = streams.begin("alice",DEMO,clock);
        var position = json.readTree("""
                [{"instId":"BTC-USDT-SWAP","posSide":"long","mgnMode":"isolated","pos":"1","uTime":"NOW"}]
                """.replace("NOW",String.valueOf(T.toEpochMilli())));
        f.receive("positions",position,T);
        when(clock.instant()).thenReturn(T.plusSeconds(31));
        balance(f,T.plusSeconds(31),"61");
        f.reconciled(f.version(),true);
        cache.drain();
        assertThat(view().status()).isEqualTo("STALE");
        assertThat(view().account()).isNull();
    }

    @Test void untrustedOrExpiredLiquidityIsNeverPresentedAsCurrent() {
        pulse.market(book(T));
        cache.drain();
        var observed = view().liquidity();
        assertThat(observed.bidDepth()).isEqualByComparingTo("5");
        assertThat(observed.askDepth()).isEqualByComparingTo("7");
        pulse.marketTrust(BTC,false,"GAP");
        assertThat(view().liquidity()).isNull();
        pulse.marketTrust(BTC,true,null);
        assertThat(view().liquidity()).isNull();
        pulse.market(book(T));
        cache.drain();
        assertThat(view().liquidity()).isNotNull();
        when(clock.instant()).thenReturn(T.plusSeconds(10));
        assertThat(view().liquidity()).isNull();
    }

    @Test void coalescedBurstsRemainBoundedAndExposeOnlyTheirLatestAccountAndBook() {
        var f = streams.begin("alice",DEMO,clock);
        int events = 16_384;
        int drains = 0;
        long start = 0;
        for (int i=-2048; i<events; i++) {
            if (i==0) start = System.nanoTime();
            balance(f,T,String.valueOf(Math.floorMod(i,90)));
            pulse.market(book(T));
            if (Math.floorMod(i,64)==63) {
                f.reconciled(f.version(),true);
                cache.drain();
                if (i>=0 && view().account().version()==f.version()) drains++;
            }
        }
        long elapsed = System.nanoTime() - start;
        assertThat(drains).isEqualTo(events / 64);
        assertThat(view().account().usdtAvailable()).isEqualByComparingTo(String.valueOf((events-1)%90));
        assertThat(view().liquidity().askDepth()).isEqualByComparingTo("7");
        System.out.printf("Synthetic local risk projection accountEvents=%d bookEvents=%d drains=%d elapsedMs=%d%n",
                events,events,drains,elapsed/1_000_000);
        for (int i=0; i<=PreTradeRiskSnapshots.MAX_OWNERS; i++) {
            var owner = "fixture"+i;
            var stream = streams.begin(owner,DEMO,clock);
            balance(stream,T,"13");
            stream.reconciled(stream.version(),true);
        }
        cache.drain();
        assertThat(view().account()).isNull();
        var last = "fixture"+PreTradeRiskSnapshots.MAX_OWNERS;
        AuthUserContext.runAs(last, () -> assertThat(cache.snapshot(last,DEMO,BTC).account().usdtAvailable())
                .isEqualByComparingTo("13"));
        cache.close();
        assertThat(view().account()).isNull();
        assertThat(view().liquidity()).isNull();
    }

    @Test void aBoundaryBetweenShanghaiTradingDaysInvalidatesTheProjectionEvenWithinItsTimeToLive() {
        Instant last = Instant.parse("2026-12-22T15:59:59Z");
        when(clock.instant()).thenReturn(last);
        var f = streams.begin("alice",DEMO,clock);
        balance(f,last,"75");
        f.reconciled(f.version(),true);
        cache.drain();
        assertThat(view().account()).isNotNull();
        when(clock.instant()).thenReturn(last.plusSeconds(1));
        assertThat(view().status()).isEqualTo("STALE");
        assertThat(view().account()).isNull();
    }

    @Test void workerConsumesOnlyLocalEventsAndRetiresItsSubscriptionOnShutdown() throws Exception {
        var events = new ExecutionPulse();
        var local = new PrivateAccountSnapshots(events);
        var service = new PreTradeRiskSnapshots(events,local,DEMO,clock);
        var drained = new CountDownLatch(1);
        events.observe(new ExecutionPulse.Observer() {
            @Override public void measure(String name,long elapsed) {
                if ("risk_precompute".equals(name)) drained.countDown();
            }
        });
        var stream = local.begin("alice",DEMO,clock);
        try {
            service.start();
            balance(stream,T,"30");
            stream.reconciled(stream.version(),true);
            assertThat(drained.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(AuthUserContext.currentUsername()).isEmpty();
            AuthUserContext.runAs("alice", () -> assertThat(service.snapshot("alice",DEMO,BTC)
                    .account().usdtAvailable()).isEqualByComparingTo("30"));
        } finally {
            service.close();
        }
        balance(stream,T,"40");
        stream.reconciled(stream.version(),true);
        service.drain();
        AuthUserContext.runAs("alice", () -> assertThat(service.snapshot("alice",DEMO,BTC).account()).isNull());
    }

    private static MarketEvent.BookEvent book(Instant at) {
        var bids = List.of(level("99","3"),level("98","2"));
        var asks = List.of(level("101","4"),level("102","3"));
        return new MarketEvent.BookEvent(BTC,bids,asks,null,at,at);
    }

    private static MarketEvent.BookLevel level(String price, String size) {
        return new MarketEvent.BookLevel(new BigDecimal(price),new BigDecimal(size));
    }
}

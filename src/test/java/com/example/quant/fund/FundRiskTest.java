package com.example.quant.fund;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class FundRiskTest {
    private static final Instant NOW = Instant.parse("2026-12-14T11:34:45Z");
    private static final FundConfig CONFIG = FundConfig.defaults();
    private static final FundRisk.State INITIAL = FundRisk.State.initial();

    private static BigDecimal n(String value) { return new BigDecimal(value); }

    private static FundRisk.Snapshot account(Instant now, String start, String peak, String equity) {
        return new FundRisk.Snapshot(now, now, LocalDate.ofInstant(now, FundRisk.ZONE),
                n(start), n(peak), n(equity), true, true, true);
    }

    private static FundRisk.Entry entry(String quantity, String stop, String costs, boolean attached, boolean nervous) {
        // Arithmetic fixtures only. No price feed or assumed fill.
        return new FundRisk.Entry(0, "BTC-USDT-SWAP", 2, true, nervous,
                n("100"), n(stop), n(quantity), n(costs), attached, n("1"));
    }

    private static FundRisk.Decision check(FundRisk.Entry entry) {
        return FundRisk.assess(CONFIG, INITIAL, account(NOW,"1000","1000","1000"), entry, NOW);
    }

    @Test
    void fixedPercentDualAndHardCapsUseTheTightestAmount() {
        var c = new FundConfig(0, n("1000"), 1, 20, new FundConfig.Limit(n("8"), null),
                new FundConfig.Limit(n("20"), n("3")), new FundConfig.Limit(null, n("25")));
        assertEquals(0, n("8").compareTo(c.tradeBudget(n("1000"), false)));
        assertEquals(0, n("4").compareTo(c.tradeBudget(n("1000"), true)));
        assertEquals(0, n("20").compareTo(c.dailyBudget(n("1000"))));
        assertEquals(0, n("15").compareTo(c.dailyBudget(n("500"))));
        assertEquals(0, n("150").compareTo(c.drawdownBudget(n("1000"))));
        assertEquals(0, n("200").compareTo(CONFIG.tradeBudget(n("100000"), false)));
        assertThrows(IllegalArgumentException.class, () -> new FundConfig.Limit(null, null));
        assertThrows(IllegalArgumentException.class, () -> new FundConfig.Limit(n("0"), n("1")));
        assertThrows(IllegalArgumentException.class, () -> new FundConfig.Limit(null, n("1.000000001")));
        assertThrows(IllegalArgumentException.class, () -> new FundConfig.Limit(null, n("101")));
        assertThrows(IllegalArgumentException.class, () -> new FundConfig(0, n("100"), 21, 20,
                c.trade(), c.daily(), c.drawdown()));
    }

    @Test
    void strictOnePercentEvenIfHigherBudgetConfigured() {
        var c = new FundConfig(0, n("1000"), 1, 20, new FundConfig.Limit(n("50"), null),
                CONFIG.daily(), CONFIG.drawdown());
        var d = FundRisk.assess(c, INITIAL, account(NOW, "1000","1000","1000"),
                entry("1","91","1",true,false), NOW);
        assertEquals("TRADE_LIMIT", d.reason());
        assertTrue(d.keepProtectiveStops());
        assertTrue(d.cancelExposureIncreasingOrders());
    }

    @Test
    void neverAuthorizesTradingAndRejectsIncompleteProtectionCostsAndLeveragedExposure() {
        assertEquals("EXAM_UNVERIFIED", check(entry("1","96","1",true,false)).reason());
        assertEquals("TRADE_LIMIT", check(entry("1","96","1.01",true,false)).reason());
        assertEquals("TRADE_LIMIT", check(entry("1","98","0.51",true,true)).reason());
        assertEquals("STOP_INVALID", check(entry("1","98","0",false,false)).reason());
        assertEquals("STOP_INVALID", check(entry("1","100","0",true,false)).reason());
        assertEquals("ENTRY_INVALID", check(entry("1","98","-1",true,false)).reason());
        assertEquals("EXAM_UNVERIFIED", check(entry("10","99.99","0.1",true,false)).reason());
        assertEquals("EXPOSURE_LIMIT", check(entry("10.01","99.99","0.1",true,false)).reason());
        var proposed = entry("1","96","0.5",true,false);
        assertEquals("EXAM_UNVERIFIED", FundRisk.assess(CONFIG, INITIAL,
                account(NOW, "1000","1000","975"), proposed, NOW).reason());
        assertEquals("INSUFFICIENT_HEADROOM", FundRisk.assess(CONFIG, INITIAL,
                account(NOW, "1000","1000","974.5"), proposed, NOW).reason());
    }

    @Test
    void verifiesMarginStopBufferAndHalfSizeSeparatelyFromTheLossBudget() {
        var lowLeverage = new FundRisk.Entry(0, "ETH-USDT-SWAP", 1, false, false, n("100"),
                n("100.1"), n("9.1"), n("0.01"), true, n("1"));
        assertEquals("EXPOSURE_LIMIT", check(lowLeverage).reason());
        var highLeverage = new FundRisk.Entry(0, "ETH-USDT-SWAP", 20, false, false, n("100"),
                n("104"), n("1"), n("0.01"), true, n("1"));
        assertEquals("STOP_BUFFER", check(highLeverage).reason());
        assertEquals("NERVOUS_SIZE", check(entry("6", "99.9", "0.01", true, true)).reason());
        assertEquals("EXAM_UNVERIFIED", check(entry("1", "98", "0.50", true, true)).reason());
    }

    @Test
    void staleDataAndMissingProtectionLatchWithoutDroppingStops() {
        var stale = account(NOW.minusSeconds(6), "1000","1000","1000");
        assertEquals("ACCOUNT_UNVERIFIED", FundRisk.assess(CONFIG, INITIAL, stale, null, NOW).reason());
        var unprotected = new FundRisk.Snapshot(NOW, NOW, stale.day(), n("1000"), n("1000"),
                n("1000"),true,false,false);
        var d = FundRisk.assess(CONFIG, INITIAL, unprotected, null, NOW);
        assertEquals("PROTECTION_UNCONFIRMED", d.state().brake());
        assertTrue(d.keepProtectiveStops());
        var oldQuote = new FundRisk.Snapshot(NOW, NOW.minusSeconds(6), stale.day(), n("1000"), n("1000"),
                n("1000"), true,true,true);
        assertEquals("QUOTE_STALE", FundRisk.assess(CONFIG, INITIAL, oldQuote, null, NOW).reason());
    }

    @Test
    void drawdownRequiresManualReviewFreshRecoveryAndNoEntry() {
        var tripped = FundRisk.assess(CONFIG, INITIAL, account(NOW,"860","1000","850"), null, NOW).state();
        assertEquals("DRAWDOWN", tripped.brake());
        var later = NOW.plusSeconds(1);
        var recovered = account(later,"860","1000","855");
        assertEquals("BRAKE_LOCKED", FundRisk.assess(CONFIG, tripped, recovered, null, later).reason());
        var pending = tripped.requestReview();
        assertEquals("BRAKE_LOCKED", FundRisk.assess(CONFIG, pending, recovered,
                entry("1","96","0",true,false), later).reason());
        var stillDown = account(later, "860","1000","850");
        assertEquals("DRAWDOWN", FundRisk.assess(CONFIG, pending, stillDown, null, later).reason());
        assertEquals("REVIEWED_RESEARCH_ONLY", FundRisk.assess(CONFIG, pending, recovered, null, later).reason());
    }

    @Test
    void dailyLockCannotClearIntradayEvenIfEquityRecovers() {
        var locked = FundRisk.assess(CONFIG, INITIAL, account(NOW,"1000","1000","970"), null, NOW).state();
        assertEquals("DAILY_LOSS", locked.brake());
        var next = NOW.plusSeconds(1);
        var withinDay = FundRisk.assess(CONFIG, locked.requestReview(),
                account(next,"1000","1000","990"), null, next);
        assertEquals("DAILY_LOSS", withinDay.reason());
        var tomorrow = NOW.plusSeconds(86400);
        var rechecked = FundRisk.assess(CONFIG, withinDay.state().requestReview(),
                account(tomorrow,"990","1000","990"), null, tomorrow);
        assertEquals("REVIEWED_RESEARCH_ONLY", rechecked.reason());
        assertEquals(0, n("1000").compareTo(rechecked.state().peak()));
    }
}

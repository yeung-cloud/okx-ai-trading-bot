package com.example.quant.agent.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

import com.example.quant.agent.platform.SingleSymbolEntryRisk.Book;
import com.example.quant.agent.platform.SingleSymbolEntryRisk.SignalChanged;
import com.example.quant.agent.platform.SingleSymbolEntryRisk.SignalWindow;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SingleSymbolBookConfirmationTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private final OkxInstrumentRules rules = new OkxInstrumentRules(SYMBOL, BigDecimal.ONE, "ETH",
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.1"));
    private final Instant at = Instant.ofEpochMilli(System.currentTimeMillis() - 200);
    private final Instant initial = at.minusMillis(100);
    private Instant clock = at;
    private BookEvent update;
    private final BigDecimal base = new BigDecimal("100");
    private final List<BookLevel> prefix = List.of(level("100.01", "1"), level("100.02", "1"), level("100.03", "1"),
            level("100.04", "1"), level("100.05", "1"));

    private static BookLevel level(String price, String qty) {
        return new BookLevel(new BigDecimal(price), new BigDecimal(qty));
    }

    private BookEvent snapshot(List<BookLevel> levels, Instant ts) {
        return new BookEvent(SYMBOL, List.of(level("100","9")), levels, null, ts, at);
    }

    private SingleSymbolBookConfirmation guard(boolean maker) {
        var window = new SignalWindow(initial, initial, initial, initial.minusSeconds(10), 2, new BigDecimal("0.5"),
                () -> clock).watchBook(() -> update);
        return new SingleSymbolBookConfirmation(window, rules, true, maker, base, new BigDecimal("6"),
                new BigDecimal("0.1"), new Book(new BigDecimal("100.01"), BigDecimal.TEN,
                        initial.toEpochMilli(), base, prefix));
    }

    @Test void sameTruncatedPrefixReusesTheOriginalDepthProof() {
        var guard = guard(false);
        update = snapshot(prefix, at);
        guard.verify(rest);
        guard.beforeSend();
        verifyNoInteractions(rest);
    }

    @ParameterizedTest
    @CsvSource({"100.54, true", "100.55, false"})
    void postOnlyComparesTheNormalizedPassiveQuoteAgainstTheOriginalSignal(String price, boolean allowed) {
        var guard = guard(true);
        update = new BookEvent(SYMBOL, List.of(level(price,"1")), List.of(level("100.6","7")), null, at, at);
        if (allowed) guard.beforeSend();
        else assertRejected("ENTRY_SIGNAL_DRIFT", guard::beforeSend);
        verifyNoInteractions(rest);
    }

    @ParameterizedTest
    @CsvSource({"complete,ALLOW", "thin,ENTRY_BOOK_DEPTH_CHANGED", "stale,ENTRY_BOOK_UNCONFIRMED",
            "staleDrift,ENTRY_BOOK_UNCONFIRMED", "drift,ENTRY_SIGNAL_DRIFT", "disconnected,ENTRY_BOOK_UNCONFIRMED",
            "expired,ENTRY_SIGNAL_STALE", "newerAgain,ENTRY_BOOK_UNCONFIRMED"})
    void changedTruncatedSideCanOnlyUseOneFreshCompleteRead(String scenario, String expected) {
        var guard = guard(false);
        update = snapshot(List.of(level("100.01","0.3")), at);
        when(rest.publicGet(contains("/market/books?instId=ETH-USDT-SWAP&sz=50"))).thenAnswer(call -> {
            if (scenario.equals("disconnected")) throw new IllegalStateException("unavailable");
            if (scenario.equals("expired")) clock = initial.plusMillis(2001);
            if (scenario.equals("newerAgain")) {
                clock = at.plusMillis(10);
                update = snapshot(List.of(level("100.01","0.1")), at.plusMillis(9));
            }
            String ask = scenario.equals("drift") || scenario.equals("staleDrift") ? "100.99" : "100.01";
            String qty = scenario.equals("thin") ? "5.99" : "6";
            long ts = at.toEpochMilli() + (scenario.startsWith("stale") ? -1 : 1);
            return new ObjectMapper().valueToTree(Map.of("code","0","data",List.of(Map.of("ts",ts,
                    "asks", List.of(List.of(ask,qty)), "bids", List.of(List.of("100","20"))))));
        });
        if ("ALLOW".equals(expected)) {
            guard.verify(rest);
            guard.verify(rest);
            guard.beforeSend();
            // A second unresolved observation cannot create a read loop or extend the original TTL.
            clock = at.plusMillis(5);
            update = snapshot(List.of(level("100.01","0.2")), clock);
            assertRejected("ENTRY_BOOK_UNCONFIRMED", () -> guard.verify(rest));
            assertRejected("ENTRY_BOOK_UNCONFIRMED", guard::beforeSend);
        } else {
            assertRejected(expected, () -> guard.verify(rest));
        }
        verify(rest).publicGet(contains("/market/books"));
        verifyNoMoreInteractions(rest);
    }

    @ParameterizedTest
    @ValueSource(strings = {"crossed", "invalidPassive", "invalidSize", "invalidOrder", "missingTime", "badClock"})
    void unreliableDepthEvidenceDoesNotEscapeAsAnUnknownSubmission(String scenario) {
        var guard = guard(false);
        update = switch (scenario) {
            case "crossed" -> snapshot(List.of(level("99.9","7")), at);
            case "invalidPassive" -> new BookEvent(SYMBOL, List.of(level("100","0")),
                    List.of(level("100.1","9")), null, at, at);
            case "invalidSize" -> snapshot(List.of(level("100.01","0")), at);
            case "invalidOrder" -> snapshot(List.of(level("100.02","7"), level("100.01","1")), at);
            case "missingTime" -> snapshot(prefix, null);
            default -> {
                clock = null;
                yield snapshot(prefix, at);
            }
        };
        assertRejected("badClock".equals(scenario) ? "ENTRY_SIGNAL_STALE" : "ENTRY_BOOK_UNCONFIRMED", guard::beforeSend);
        verifyNoInteractions(rest);
    }

    @Test void conflictingQuoteReceivedLaterInTheSameExchangeMillisecondStillApplies() {
        update = snapshot(List.of(level("100.75","8")), initial);
        assertRejected("ENTRY_SIGNAL_DRIFT", guard(false)::beforeSend);
        verifyNoInteractions(rest);
    }

    private static void assertRejected(String expected, Runnable action) {
        var failed = assertThrows(SignalChanged.class, action::run);
        assertTrue(failed.getMessage().startsWith(expected + ":"), failed::getMessage);
    }
}

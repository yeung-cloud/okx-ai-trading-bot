package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.OkxRestResilience;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Optional anonymous GETs. No app, credentials, account, order gateway or database.
 * Times include the local HTTP client, network and public service, never order acceptance.
 */
public final class PublicQuoteProfile {
    private PublicQuoteProfile() {}

    static String label(String route) {
        for (var coin : List.of("BTC","ETH")) {
            String family = coin + "-USDT";
            if (("/api/v5/market/books?instId=" + family + "-SWAP&sz=50").equals(route)) return "book";
            if (("/api/v5/public/mark-price?instType=SWAP&instId=" + family + "-SWAP").equals(route)) return "mark";
            if (("/api/v5/public/position-tiers?instType=SWAP&tdMode=isolated&instFamily=" + family)
                    .equals(route)) return "tier";
        }
        throw new IllegalArgumentException("unrecognized public route");
    }

    private static final class OnlyMarketData extends OkxRestClient {
        private final Map<String, Long> durations = new ConcurrentHashMap<>();
        private final OkxRestClient anonymous;

        OnlyMarketData() {
            var properties = new OkxProperties(new OkxProperties.Api("https://www.okx.com", "", "", ""),
                    new OkxProperties.Websocket("", "", 0, 0, 0));
            anonymous = new OkxRestClient(properties, null, null, new ObjectMapper());
            ReflectionTestUtils.setField(anonymous, "resilience", OkxRestResilience.defaultInstance());
            if (anonymous.tradingMode() != TradingMode.DISABLED) throw new AssertionError("trading must be disabled");
        }

        @Override public JsonNode publicGet(String route) {
            String name = label(route);
            long start = System.nanoTime();
            JsonNode value = anonymous.publicGet(route);
            if (!"0".equals(value.path("code").asText()) || value.path("data").isEmpty())
                throw new AssertionError("empty or rejected public read");
            if (durations.put(name,System.nanoTime()-start) != null) throw new AssertionError("repeated observation");
            return value;
        }

        @Override public JsonNode privateGet(String route) { throw new AssertionError("no accounts"); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !"--public-only".equals(args[0]))
            throw new IllegalArgumentException("Use --public-only to contact the public market data service");
        var client = new OnlyMarketData();
        // Round -1 warms the same HTTP client for both variants. ABBA, alternating instruments.
        for (int round = -1; round < 10; round++) {
            String symbol = round % 2 == 0 ? "BTC-USDT-SWAP" : "ETH-USDT-SWAP";
            for (boolean combined : new boolean[]{false,true,true,false}) {
                client.durations.clear();
                long start = System.nanoTime();
                long diff = AuthUserContext.withBoundOkxAccount("public_observation",
                        () -> observe(client,symbol,combined));
                long total = System.nanoTime() - start;
                if (client.durations.size() != 3) throw new AssertionError("incomplete observation");
                System.out.printf(Locale.ROOT, "PUBLIC_ONLY %d %s %s %d %d %d %d %d%n", round, symbol,
                        combined ? "NEW" : "OLD", total, client.durations.get("book"),
                        client.durations.get("mark"), client.durations.get("tier"), diff);
                Thread.sleep(450);
            }
        }
    }

    private static long observe(OnlyMarketData client, String symbol, boolean combined) {
        // Select one tier for validation only. No margin, position or execution is simulated here.
        var band = new BigDecimal("0.10");
        SingleSymbolEntryRisk.Book book;
        SingleSymbolEntryRisk.Reads<SingleSymbolEntryRisk.Tier,SingleSymbolEntryRisk.Mark> prices;
        if (combined) {
            var quote = SingleSymbolEntryRisk.quote(client,symbol,true,band,null);
            book = quote.book();
            prices = quote.prices().apply(BigDecimal.ONE);
        } else {
            book = SingleSymbolEntryRisk.book(client,symbol,true,band);
            prices = SingleSymbolEntryRisk.readPair("risk_prices",null,
                    () -> SingleSymbolEntryRisk.tier(client,symbol,BigDecimal.ONE),
                    () -> SingleSymbolEntryRisk.mark(client,symbol));
        }
        book.requireFresh();
        prices.second().requireFresh();
        if (prices.first().mmr().signum() <= 0 || book.contracts().signum() <= 0)
            throw new AssertionError("invalid public data");
        return prices.second().timestamp() - book.timestamp();
    }
}

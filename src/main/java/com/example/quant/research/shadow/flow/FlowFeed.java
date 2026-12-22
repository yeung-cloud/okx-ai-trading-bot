package com.example.quant.research.shadow.flow;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Decode one row from an already subscribed public topic. No catalogue or IO on this path. */
final class FlowFeed {
    static final List<String> CHANNELS = List.of("books5", "trades", "open-interest", "funding-rate");
    private static final Pattern DECIMAL = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final Pattern PRINT_ID = Pattern.compile("[0-9]{1,48}");

    private FlowFeed() {}

    static void push(FlowWindow window, String symbol, String channel, JsonNode row, Instant receipt) {
        try {
            if (!row.isObject() || row.has("instId") && !symbol.equals(row.path("instId").asText())
                    || row.has("instType") && !"SWAP".equals(row.path("instType").asText()))
                throw new IllegalArgumentException();
            Instant time = timestamp(row.path("ts"));
            switch (channel) {
                case "books5" -> {
                    if (row.path("bids").size() != 5 || row.path("asks").size() != 5) {
                        window.fault(channel, "TRUNCATED", receipt);
                        return;
                    }
                    long seq = row.has("seqId") ? Long.parseLong(row.path("seqId").asText()) : -1;
                    if (seq < 0 && row.has("seqId")) throw new IllegalArgumentException();
                    window.book(time, receipt, seq, levels(row.path("bids")), levels(row.path("asks")));
                }
                case "trades" -> {
                    String side = row.path("side").asText();
                    String id = row.path("tradeId").asText();
                    double size = number(row.path("sz"));
                    if (!("buy".equals(side) || "sell".equals(side)) || !PRINT_ID.matcher(id).matches()
                            || size <= 0 || number(row.path("px")) <= 0)
                        throw new IllegalArgumentException();
                    // OKX sz already sums the aggregated prints, count is not a multiplier.
                    window.trade(time, receipt, id, "buy".equals(side) ? size : -size);
                }
                case "open-interest" -> window.interest(time, receipt, number(row.path("oi")));
                case "funding-rate" -> window.funding(time, receipt, number(row.path("fundingRate")),
                        timestamp(row.path("fundingTime")));
                default -> throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            window.fault(channel, "INVALID", receipt);
        }
    }

    private static Instant timestamp(JsonNode field) {
        long epochMillis = Long.parseLong(field.asText());
        if (epochMillis <= 0) throw new IllegalArgumentException();
        return Instant.ofEpochMilli(epochMillis);
    }

    private static double number(JsonNode field) {
        String text = field.asText();
        if (text.length() > 64 || !DECIMAL.matcher(text).matches()) throw new IllegalArgumentException();
        double value = Double.parseDouble(text);
        if (!Double.isFinite(value)) throw new IllegalArgumentException();
        return value;
    }

    private static List<Level> levels(JsonNode values) {
        if (!values.isArray()) throw new IllegalArgumentException();
        var result = new ArrayList<Level>(5);
        for (var row : values) result.add(new Level(number(row.path(0)), number(row.path(1))));
        return result;
    }
}

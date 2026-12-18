package com.example.quant.replay;

import com.example.quant.pit.PitCandleView;
import com.example.quant.pit.ReplayClock;
import com.example.quant.pit.Visibility;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.event.MarketEventListener;
import com.example.quant.realtime.event.MarketEventSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 确定性历史回放事件源：从 DB（{@code market_candle_1m}）、内存事件列表或 CSV 按可见时间非递减派发事件。
 */
public class ReplayMarketEventSource implements MarketEventSource {
    private final Map<String, List<MarketEventListener>> listenersBySymbol = new ConcurrentHashMap<>();
    private final List<MarketEvent> events;
    private volatile boolean running;

    public ReplayMarketEventSource(List<? extends MarketEvent> events) {
        List<MarketEvent> copy = new ArrayList<>();
        if (events != null) {
            for (MarketEvent e : events) {
                if (e instanceof MarketEvent.CandleEvent candle) {
                    PitCandleView.confirmed(candle).ifPresent(copy::add);
                } else if (e != null && e.symbol() != null && !e.symbol().isBlank() && e.eventTime() != null) {
                    copy.add(e);
                }
            }
        }
        copy.sort(Comparator.comparing(Visibility::availableAt).thenComparing(MarketEvent::symbol));
        this.events = List.copyOf(copy);
    }

    public static ReplayMarketEventSource fromDatabase(
            MarketCandle1mRepository repository,
            Instant fromInclusive,
            Instant toInclusive
    ) {
        // 历史单行没有可靠首见时间。按收盘模拟，将闭区间反推至开盘索引。
        var rows = repository.findByOpenTimeBetweenOrderByOpenTimeAscSymbolAsc(
                fromInclusive.minusSeconds(60), toInclusive.minusSeconds(60));
        return new ReplayMarketEventSource(rows.stream().map(ReplayMarketEventSource::toCandleEvent).toList());
    }

    /** 旧七列格式仅用于已确认的 1m 历史档案。扩展格式必须显式声明确认列。 */
    public static ReplayMarketEventSource fromCsv(Path csvPath) throws IOException {
        List<MarketEvent> loaded = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String line = reader.readLine();
            if (line == null) return new ReplayMarketEventSource(List.of());
            String[] header = line.replaceFirst("^\uFEFF", "").split(",", -1);
            List<String> required = List.of("symbol", "opentime", "open", "high", "low", "close", "volume");
            if (header.length < required.size()) throw new IOException("Incomplete candle CSV header");
            Set<String> columns = new java.util.HashSet<>();
            int confirmation = -1;
            for (int i = 0; i < header.length; i++) {
                String name = header[i].trim().toLowerCase(Locale.ROOT);
                if (name.isBlank() || !columns.add(name)
                        || (i < required.size() && !required.get(i).equals(name))) {
                    throw new IOException("Invalid candle CSV header at column " + (i + 1));
                }
                if ("confirmed".equals(name) || "confirm".equals(name)) {
                    if (confirmation >= 0) throw new IOException("Ambiguous confirmation columns");
                    confirmation = i;
                }
            }
            if (header.length > required.size() && confirmation < 0) {
                throw new IOException("Missing confirmed column in extended candle CSV");
            }
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(",", -1);
                if (parts.length != header.length) continue;
                if (confirmation >= 0) {
                    String flag = parts[confirmation].trim();
                    if (!"1".equals(flag) && !"true".equalsIgnoreCase(flag)) continue;
                }
                try {
                    String symbol = parts[0].trim().toUpperCase(Locale.ROOT);
                    Instant openTime = Instant.parse(parts[1].trim());
                    Instant closeTime = openTime.plusSeconds(60);
                    loaded.add(new MarketEvent.CandleEvent(symbol, "1m", openTime,
                            new BigDecimal(parts[2].trim()), new BigDecimal(parts[3].trim()),
                            new BigDecimal(parts[4].trim()), new BigDecimal(parts[5].trim()),
                            new BigDecimal(parts[6].trim()), true, closeTime, closeTime));
                } catch (NumberFormatException | DateTimeParseException invalidRow) {
                    // 缺字段或无法解析的行不能提供终值。
                }
            }
        }
        return new ReplayMarketEventSource(loaded);
    }

    @Override
    public void subscribe(String symbol, MarketEventListener listener) {
        if (symbol == null || symbol.isBlank() || listener == null) {
            return;
        }
        String key = symbol.trim().toUpperCase(Locale.ROOT);
        listenersBySymbol.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(listener);
    }

    @Override
    public void unsubscribe(String symbol, MarketEventListener listener) {
        if (symbol == null || symbol.isBlank() || listener == null) {
            return;
        }
        String key = symbol.trim().toUpperCase(Locale.ROOT);
        List<MarketEventListener> list = listenersBySymbol.get(key);
        if (list != null) {
            list.remove(listener);
            if (list.isEmpty()) {
                listenersBySymbol.remove(key);
            }
        }
    }

    @Override
    public Set<String> subscribedSymbols() {
        return Set.copyOf(listenersBySymbol.keySet());
    }

    @Override
    public void start() {
        start(new ReplayClock(Instant.MIN));
    }

    public void start(ReplayClock clock) {
        running = true;
        try {
            for (MarketEvent event : events) {
                if (!running) break;
                clock.advanceTo(Visibility.availableAt(event));
                String key = event.symbol().trim().toUpperCase(Locale.ROOT);
                List<MarketEventListener> listeners = listenersBySymbol.get(key);
                if (listeners == null) continue;
                for (MarketEventListener listener : listeners) {
                    listener.onEvent(event);
                }
            }
        } finally {
            running = false;
        }
    }

    @Override
    public void stop() {
        running = false;
    }

    public int totalEventCount() {
        return events.size();
    }

    private static MarketEvent.CandleEvent toCandleEvent(MarketCandle1mEntity e) {
        Instant closeTime = e.getOpenTime() == null ? null : e.getOpenTime().plusSeconds(60);
        return new MarketEvent.CandleEvent(
                e.getSymbol(), "1m", e.getOpenTime(),
                e.getOpenPrice(), e.getHighPrice(), e.getLowPrice(), e.getClosePrice(),
                e.getVolume(), e.isConfirmed(), closeTime, closeTime);
    }
}

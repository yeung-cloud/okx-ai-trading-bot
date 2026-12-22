package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipFile;
import static org.mockito.Mockito.*;

/** January public archives only. Higher time frames use the very same closed minutes. */
final class ExecutionRegimeReplayData {
    static final String BTC = "BTC-USDT-SWAP";
    static final String ETH = "ETH-USDT-SWAP";
    private static final Instant START = Instant.parse("2025-12-31T16:00:00Z");
    private static final int ROWS = 31 * 24 * 60;
    private static final Map<String,Integer> WIDTH = Map.of("1m",1,"5m",5,"15m",15,"1H",60,"4H",240);
    private final Map<String,Map<String,List<ContractCandle>>> frames = new TreeMap<>();
    final Map<String,Long> checksums = new TreeMap<>();

    ExecutionRegimeReplayData(Path root) throws IOException {
        for (String symbol : List.of(BTC,ETH)) {
            var minutes = read(root,symbol);
            Map<String,List<ContractCandle>> data = new HashMap<>();
            WIDTH.forEach((bar,width) -> data.put(bar, aggregate(minutes,width)));
            frames.put(symbol,data);
        }
    }

    private List<ContractCandle> read(Path root, String symbol) throws IOException {
        String base = symbol + "-candlesticks-2026-01";
        var minutes = new ArrayList<ContractCandle>(ROWS);
        try (var archive = new ZipFile(root.resolve(base + ".zip").toFile())) {
            var file = archive.getEntry(base + ".csv");
            if (file == null || file.getSize() < 1 || file.getSize() > 12_000_000)
                throw new IOException("Missing or invalid public candle file for " + symbol);
            checksums.put(base,file.getCrc());
            try (var reader = new BufferedReader(new InputStreamReader(archive.getInputStream(file), StandardCharsets.UTF_8))) {
                if (!"instrument_name,open,high,low,close,vol,vol_ccy,vol_quote,open_time,confirm".equals(reader.readLine()))
                    throw new IOException("Unexpected OHLCV header");
                for (String line; (line = reader.readLine()) != null;) {
                    var cells = line.split(",",-1);
                    if (cells.length != 10 || !symbol.equals(cells[0]) || !"1".equals(cells[9]))
                        throw new IOException("Invalid instrument or unconfirmed minute");
                    var bar = new ContractCandle(Instant.ofEpochMilli(Long.parseLong(cells[8])),
                            new BigDecimal(cells[1]),new BigDecimal(cells[2]),new BigDecimal(cells[3]),
                            new BigDecimal(cells[4]),new BigDecimal(cells[5]));
                    if (!DirectionCandles.valid(bar) || !bar.timestamp().equals(START.plusSeconds(minutes.size()*60L)))
                        throw new IOException("Gap, duplicate or invalid candle at minute " + minutes.size());
                    minutes.add(bar);
                }
            }
        }
        if (minutes.size() != ROWS) throw new IOException("Incomplete month");
        return List.copyOf(minutes);
    }

    private static List<ContractCandle> aggregate(List<ContractCandle> minutes,int width) {
        if (width == 1) return minutes;
        var result = new ArrayList<ContractCandle>();
        for (int i = 0; i + width <= minutes.size(); i += width) {
            var first = minutes.get(i);
            BigDecimal high = first.high(), low = first.low(), volume = BigDecimal.ZERO;
            for (int j = i; j < i + width; j++) {
                var bar = minutes.get(j);
                high = high.max(bar.high());
                low = low.min(bar.low());
                volume = volume.add(bar.volume());
            }
            result.add(new ContractCandle(first.timestamp(),first.open(),high,low,
                    minutes.get(i + width - 1).close(),volume));
        }
        return List.copyOf(result);
    }

    List<ContractCandle> closed(String symbol, String frame, Instant cutoff, int count) {
        int width = WIDTH.get(frame);
        int end = Math.toIntExact(Duration.between(START,cutoff).toMinutes() / width);
        var series = frames.get(symbol).get(frame);
        if (end < 1 || end > series.size()) throw new IllegalArgumentException("Window outside archive");
        return series.subList(Math.max(0,end-count),end);
    }

    void provide(OkxMarketService market, Instant cutoff) {
        when(market.candles(anyString(),anyString(),anyInt(),any(Duration.class))).thenAnswer(call ->
                closed(call.getArgument(0),call.getArgument(1),cutoff,call.getArgument(2)));
    }
}

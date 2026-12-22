package com.example.quant.replay;

import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.dto.ContractCandle;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 1m K 线落库与补数服务（供 P2 回放与 P4 WS 批量落库复用）。
 */
@Service
public class MarketCandle1mService {
    private static final Logger log = LoggerFactory.getLogger(MarketCandle1mService.class);

    private final MarketCandle1mRepository repository;
    private final OkxMarketService okxMarketService;
    private final int retentionDays;

    @Autowired
    public MarketCandle1mService(
            MarketCandle1mRepository repository,
            @Autowired(required = false) OkxMarketService okxMarketService,
            @Value("${quant.replay.candle-retention-days:30}") int retentionDays
    ) {
        this.repository = repository;
        this.okxMarketService = okxMarketService;
        this.retentionDays = Math.max(1, retentionDays);
    }

    @Transactional
    public int upsertCandles(String symbol, List<MarketCandle1mEntity> candles) {
        if (symbol == null || symbol.isBlank() || candles == null || candles.isEmpty()) {
            return 0;
        }
        String normalizedSymbol = symbol.trim().toUpperCase();
        int saved = 0;
        for (MarketCandle1mEntity item : candles) {
            if (item == null || !item.validOhlcv()
                    || item.getSymbol() != null && !normalizedSymbol.equalsIgnoreCase(item.getSymbol().trim())) continue;
            MarketCandle1mEntity entity = repository.findBySymbolAndOpenTime(normalizedSymbol, item.getOpenTime())
                    .orElseGet(MarketCandle1mEntity::new);
            // A late in-progress update cannot roll back a confirmed close. Equal OHLCV from another
            // feed keeps its first verified receipt, a correction has to earn a new effective time.
            if (entity.getCreatedAt() != null && entity.isConfirmed() && !item.isConfirmed()) continue;
            if (entity.getValueAvailableAt() != null && sameValues(entity,item)) continue;
            Instant now = Instant.now().plusNanos(999).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            if (entity.getCreatedAt() == null) entity.setCreatedAt(now);
            entity.setValueAvailableAt(now);
            entity.setSymbol(normalizedSymbol);
            entity.setOpenTime(item.getOpenTime());
            entity.setOpenPrice(item.getOpenPrice());
            entity.setHighPrice(item.getHighPrice());
            entity.setLowPrice(item.getLowPrice());
            entity.setClosePrice(item.getClosePrice());
            entity.setVolume(item.getVolume());
            entity.setQuoteVolume(item.getQuoteVolume());
            entity.setConfirmed(item.isConfirmed());
            entity.setSource(item.getSource() == null ? "REST" : item.getSource());
            repository.save(entity);
            saved++;
        }
        return saved;
    }

    private static boolean sameValues(MarketCandle1mEntity a, MarketCandle1mEntity b) {
        return a.isConfirmed() == b.isConfirmed() && equal(a.getOpenPrice(), b.getOpenPrice())
                && equal(a.getHighPrice(), b.getHighPrice()) && equal(a.getLowPrice(), b.getLowPrice())
                && equal(a.getClosePrice(), b.getClosePrice()) && equal(a.getVolume(), b.getVolume())
                && (b.getQuoteVolume() == null || equal(a.getQuoteVolume(), b.getQuoteVolume()));
    }

    private static boolean equal(java.math.BigDecimal a, java.math.BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    /**
     * 通过 OKX REST 补齐指定币种最近 1m 已收盘 K 线。
     */
    @Transactional
    public int backfillFromOkxRest(String symbol, int limit) {
        if (okxMarketService == null || symbol == null || symbol.isBlank()) {
            return 0;
        }
        String normalized = symbol.trim().toUpperCase();
        List<ContractCandle> raw = okxMarketService.candles(normalized, "1m", Math.max(1, Math.min(limit, 300)));
        if (raw == null || raw.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now();
        List<MarketCandle1mEntity> entities = raw.stream()
                .filter(c -> c != null && c.timestamp() != null)
                .map(c -> {
                    MarketCandle1mEntity e = new MarketCandle1mEntity();
                    e.setSymbol(normalized);
                    e.setOpenTime(c.timestamp());
                    e.setOpenPrice(c.open());
                    e.setHighPrice(c.high());
                    e.setLowPrice(c.low());
                    e.setClosePrice(c.close());
                    e.setVolume(c.volume());
                    e.setConfirmed(true);
                    e.setSource("REST_BACKFILL");
                    e.setCreatedAt(now);
                    return e;
                })
                .toList();
        int count = upsertCandles(normalized, entities);
        log.debug("Backfilled 1m candles symbol={} count={}", normalized, count);
        return count;
    }

    @Transactional
    public long purgeExpired(Instant now) {
        Instant cutoff = (now == null ? Instant.now() : now).minus(Duration.ofDays(retentionDays));
        return repository.deleteByOpenTimeBefore(cutoff);
    }
}

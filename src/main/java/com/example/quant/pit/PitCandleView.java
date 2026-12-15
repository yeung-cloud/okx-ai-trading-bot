package com.example.quant.pit;

import com.example.quant.realtime.event.MarketEvent.CandleEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 已收盘行情快照。K 线收盘边界含等号，另有接收时间时不得提前使用。 */
public record PitCandleView(Instant asOf, List<CandleEvent> closed) {
    public PitCandleView {
        Objects.requireNonNull(asOf);
        closed = closed.stream()
                .flatMap(c -> confirmed(c).stream())
                .filter(c -> !c.eventTime().isAfter(asOf))
                .sorted(Comparator.comparing(CandleEvent::openTime))
                .toList();
    }

    /** 规则引擎的 1m 序列已按开盘时间排列，保留原顺序。 */
    public static List<CandleEvent> closedMinutes(List<CandleEvent> bars, Instant asOf) {
        if (bars == null || asOf == null) return List.of();
        return bars.stream().filter(c -> c != null && "1m".equals(c.bar()))
                .flatMap(c -> confirmed(c).stream())
                .filter(c -> !c.eventTime().isAfter(asOf))
                .toList();
    }

    /** 仅接受明确支持的固定周期，避免将月线 M 误当分钟 m。 */
    private static Duration width(String bar) {
        return switch (bar) {
            case "1s" -> Duration.ofSeconds(1);
            case "1m" -> Duration.ofMinutes(1);
            case "3m" -> Duration.ofMinutes(3);
            case "5m" -> Duration.ofMinutes(5);
            case "15m" -> Duration.ofMinutes(15);
            case "30m" -> Duration.ofMinutes(30);
            case "1H", "1h" -> Duration.ofHours(1);
            case "2H", "2h" -> Duration.ofHours(2);
            case "4H", "4h" -> Duration.ofHours(4);
            case "6H", "6Hutc", "6h" -> Duration.ofHours(6);
            case "12H", "12Hutc", "12h" -> Duration.ofHours(12);
            case "1D", "1Dutc", "1d" -> Duration.ofDays(1);
            case "2D", "2Dutc" -> Duration.ofDays(2);
            case "3D", "3Dutc" -> Duration.ofDays(3);
            case "1W", "1Wutc" -> Duration.ofDays(7);
            default -> null;
        };
    }

    public static Optional<CandleEvent> confirmed(CandleEvent c) {
        if (c == null || !c.confirmed() || c.openTime() == null || c.eventTime() == null
                || c.symbol() == null || c.symbol().isBlank() || c.bar() == null
                || c.open() == null || c.high() == null || c.low() == null || c.close() == null
                || c.volume() == null || c.volume().signum() < 0 || c.low().signum() <= 0
                || c.high().compareTo(c.open().max(c.close())) < 0
                || c.low().compareTo(c.open().min(c.close())) > 0) {
            return Optional.empty();
        }
        Duration width = width(c.bar());
        if (width == null) return Optional.empty();
        Instant close = c.openTime().plus(width);
        Instant available = Visibility.availableAt(c);
        Instant time = available.isBefore(close) ? close : available;
        Instant received = c.receivedAt() == null || c.receivedAt().isBefore(close) ? time : c.receivedAt();
        if (time.equals(c.eventTime()) && received.equals(c.receivedAt())) return Optional.of(c);
        return Optional.of(new CandleEvent(c.symbol(), c.bar(), c.openTime(), c.open(), c.high(),
                c.low(), c.close(), c.volume(), true, time, received));
    }
}

package com.example.quant.news;

import com.example.quant.pit.PointInTimeClock;
import com.example.quant.pit.Visibility;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class MacroCalendarProvider {
    private final MarketNewsSettings settings;
    private final MarketNewsHttp http;
    private final PointInTimeClock clock;
    private record Snapshot(Instant receivedAt, List<Release> releases) {}
    private volatile List<Snapshot> remote = List.of();
    private volatile Instant nextRefresh = Instant.MIN;

    @Autowired
    public MacroCalendarProvider(MarketNewsSettings settings, MarketNewsHttp http) {
        this(settings, http, Instant::now);
    }

    MacroCalendarProvider(MarketNewsSettings settings, MarketNewsHttp http, PointInTimeClock clock) {
        this.clock = clock;
        this.settings = settings;
        this.http = http;
    }

    public record Release(Instant time, String name) {}

    public Optional<Release> quietWindow(Instant now) {
        var known = remote.stream().filter(s -> Visibility.visibleBefore(s.receivedAt(), now))
                .findFirst().stream().flatMap(s -> s.releases().stream());
        return Stream.concat(settings.macroEvents().stream().map(t -> new Release(t, "已配置重大宏观数据")), known)
                .filter(r -> !now.isBefore(r.time().minusSeconds(900)) && !now.isAfter(r.time().plusSeconds(1200)))
                .min(java.util.Comparator.comparing(Release::time));
    }

    // Called only by the news scheduler. Retain the last good calendar during provider outages.
    void refresh(Instant now) throws IOException {
        if (!settings.hasFinnhub() || now.isBefore(nextRefresh)) {
            return;
        }
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        JsonNode calendar = http.json("https://finnhub.io/api/v1/calendar/economic?from=" + today.minusDays(1)
                + "&to=" + today.plusDays(7), Map.of("X-Finnhub-Token", settings.finnhubApiKey())).path("economicCalendar");
        if (!calendar.isArray()) {
            throw new IOException("Invalid economic calendar");
        }
        List<Release> releases = new ArrayList<>();
        for (JsonNode item : calendar) {
            if (!"high".equalsIgnoreCase(item.path("impact").asText())) {
                continue;
            }
            String timestamp = item.path("time").asText("").trim().replace(' ', 'T');
            try {
                Instant time = timestamp.endsWith("Z") ? Instant.parse(timestamp)
                        : LocalDateTime.parse(timestamp).toInstant(ZoneOffset.UTC);
                releases.add(new Release(time, NewsHeadline.text(item.path("event").asText("宏观数据"), 120)));
            } catch (DateTimeParseException ignored) {
                // A malformed release should not suppress other releases in the same response.
            }
        }
        // 每小时刷新，保留最近一天的快照，迟到的日历不得改写较早决策。
        var latest = new Snapshot(clock.now(), List.copyOf(releases));
        remote = Stream.concat(Stream.of(latest), remote.stream()).limit(25).toList();
        nextRefresh = now.plusSeconds(3600);
    }
}

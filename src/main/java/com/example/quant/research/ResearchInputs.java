package com.example.quant.research;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Optional operator-supplied local archive. There is no URL, upload endpoint or write path. */
@Component
final class ResearchInputs {
    record Mapping(String symbol, String chain, String address, String kind, String source,
                   Instant observedAt, Instant availableAt, Instant expiresAt) {}
    record Observation(String chain, String address, String field, String value, String source,
                       Instant observedAt, Instant availableAt, Instant expiresAt) {}
    record Publication(String symbol, String title, String url, String originUrl, String source,
                       String status, String sentiment, Instant observedAt, Instant availableAt) {}
    record Snapshot(List<Mapping> mappings, List<Observation> chain, List<Publication> news) {
        Snapshot {
            mappings = mappings == null ? List.of() : List.copyOf(mappings);
            chain = chain == null ? List.of() : List.copyOf(chain);
            news = news == null ? List.of() : List.copyOf(news);
        }
    }
    static final Snapshot EMPTY = new Snapshot(List.of(), List.of(), List.of());
    private static final int MAX_BYTES = 512 * 1024;
    private final ObjectReader reader;
    private final String archive;

    ResearchInputs(ObjectMapper mapper, @Value("${quant.research.evidence-file:}") String archive) {
        this.reader = strictReader(mapper, Snapshot.class);
        this.archive = archive;
    }

    static ObjectReader strictReader(ObjectMapper json, Class<?> type) {
        return json.readerFor(type)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    Snapshot read(Instant asOf) {
        if (archive == null || !archive.endsWith(".json")) return EMPTY;
        try {
            Path path = Path.of(archive);
            if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !path.toRealPath().equals(path) || Files.size(path) > MAX_BYTES) return EMPTY;
            var modified = Files.getLastModifiedTime(path);
            if (!modified.toInstant().isBefore(asOf)) return EMPTY;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES || !Files.getLastModifiedTime(path).equals(modified)) return EMPTY;
                Snapshot snapshot = reader.readValue(bytes);
                return snapshot == null ? EMPTY : snapshot;
            }
        } catch (IOException | RuntimeException ignored) {
            // An optional malformed source must neither break research nor disclose its path/content.
            return EMPTY;
        }
    }

    static boolean visible(Instant observed, Instant available, Instant asOf) {
        return observed != null && available != null && observed.isBefore(asOf) && available.isBefore(asOf)
                && !available.isBefore(observed);
    }

    static boolean validSource(String source) {
        return source != null && source.matches("[\\p{L}0-9._ -]{1,48}") && !source.isBlank()
                && !source.matches("(?i).*(?:token|bearer|api[_ -]?key|secret|sk-).*");
    }
}

package com.example.quant.research;

import com.example.quant.research.ResearchInputs.Observation;
import com.example.quant.research.ResearchInputs.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Optional Ethereum ERC-20 address concentration, not ownership or a same-block attestation. */
@Component
final class BlockscoutSource implements AutoCloseable {
    private static final String ENDPOINT = "https://api.blockscout.com/1/api/v2/tokens/";
    interface Transport { JsonNode get(String url) throws IOException; }
    private final ResearchInputs inputs;
    private final boolean enabled;
    private final Clock clock;
    private final Transport transport;
    private final ThreadPoolExecutor worker = ResearchWorkers.single("research-blockscout");
    private volatile List<Observation> samples = List.of();
    private int cursor;

    @Autowired
    BlockscoutSource(ResearchInputs inputs, ObjectMapper json,
                     @Value("${quant.research.enabled:true}") boolean research,
                     @Value("${quant.research.blockscout-enabled:false}") boolean enabled,
                     @Value("${quant.research.blockscout-key:}") String key) {
        this(inputs, research && enabled && key.matches("[A-Za-z0-9_.-]{8,256}"), Clock.systemUTC(),
                url -> get(json, url, key));
    }

    BlockscoutSource(ResearchInputs inputs, boolean enabled, Clock clock, Transport transport) {
        this.inputs = inputs;
        this.enabled = enabled;
        this.clock = clock;
        this.transport = transport;
    }

    @Autowired(required = false)
    void watch(com.example.quant.latency.ExecutionPulse pulse) { pulse.watch("research_chain",worker); }

    @Scheduled(fixedDelay = 60000, initialDelay = 10000)
    void schedule() {
        if (!enabled) return;
        try { worker.execute(() -> poll(inputs.read(clock.instant()))); }
        catch (RejectedExecutionException ignored) { /* A missed poll is missing data. */ }
    }

    List<Observation> samples() { return samples; }

    void poll(Snapshot snapshot) {
        if (!enabled) return;
        var now = clock.instant();
        var symbols = snapshot.mappings().stream()
                .filter(m -> "ethereum".equals(m.chain()) && m.symbol() != null && m.symbol().endsWith("-USDT-SWAP"))
                .map(ResearchInputs.Mapping::symbol).distinct().toList();
        if (symbols.isEmpty()) return;
        String symbol = symbols.get(Math.floorMod(cursor++, symbols.size()));
        var identity = ChainCheck.assess(symbol, now, snapshot.mappings(), List.of());
        String address = identity.address();
        if (!"ethereum".equals(identity.chain()) || !ChainCheck.validAddress(address)
                || samples.stream().anyMatch(s -> address.equals(s.address())
                && s.availableAt().isAfter(now.minusSeconds(300)))) return;
        try {
            String url = ENDPOINT + address;
            var token = transport.get(url);
            if (!address.equalsIgnoreCase(token.path("address_hash").asText())
                    || !"ERC-20".equals(token.path("type").asText())) return;
            var supply = positive(token.path("total_supply"));
            var items = transport.get(url + "/holders").path("items");
            if (!items.isArray() || items.size() < 10) return;
            var accounts = new HashSet<String>();
            var total = BigDecimal.ZERO;
            var previous = supply;
            for (int i = 0; i < 10; i++) {
                var item = items.path(i);
                String holder = item.at("/address/hash").asText().toLowerCase(Locale.ROOT);
                var amount = positive(item.path("value"));
                if (!ChainCheck.validAddress(holder) || !accounts.add(holder) || amount.compareTo(previous) > 0) return;
                previous = amount;
                total = total.add(amount);
            }
            if (total.compareTo(supply) > 0) return;
            String ratio = total.movePointRight(2).divide(supply, 8, RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString();
            // A poll completed after T can only contribute to later decisions, even across a retry.
            var receipt = clock.instant();
            var next = new ArrayList<Observation>();
            next.add(new Observation("ethereum", address, "top10Pct", ratio, "Blockscout", receipt, receipt, null));
            samples.stream().limit(119).forEach(next::add);
            samples = List.copyOf(next);
        } catch (IOException | RuntimeException ignored) {
            // Never synthesize zeros or log upstream bodies/credentials.
        }
    }

    private static BigDecimal positive(JsonNode n) throws IOException {
        if (!n.asText().matches("[1-9][0-9]{0,77}")) throw new IOException("Invalid amount");
        return new BigDecimal(n.asText());
    }

    private static JsonNode get(ObjectMapper json, String url, String key) throws IOException {
        var http = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            http.setConnectTimeout(2000);
            http.setReadTimeout(3000);
            http.setInstanceFollowRedirects(false);
            http.setRequestProperty("Authorization", "Bearer " + key);
            if (http.getResponseCode() != 200) throw new IOException("Unavailable");
            try (var input = http.getInputStream()) {
                byte[] bytes = input.readNBytes(262145);
                if (bytes.length > 262144) throw new IOException("Oversized response");
                return json.readTree(bytes);
            }
        } finally {
            http.disconnect();
        }
    }

    @PreDestroy @Override public void close() { worker.shutdownNow(); }
}

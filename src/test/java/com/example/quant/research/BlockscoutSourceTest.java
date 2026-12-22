package com.example.quant.research;

import com.example.quant.research.ResearchInputs.Mapping;
import com.example.quant.research.ResearchInputs.Snapshot;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.example.quant.research.ResearchEvidenceTest.*;
import static org.assertj.core.api.Assertions.assertThat;

class BlockscoutSourceTest {
    private final Snapshot inputs = new Snapshot(List.of(MAP), List.of(), List.of());
    private final List<String> requests = new ArrayList<>();
    private final Clock clock = Clock.fixed(T, ZoneOffset.UTC);

    private BlockscoutSource source(boolean enabled, String supply, int size) {
        return new BlockscoutSource(new ResearchInputs(JSON, ""), enabled, clock, url -> {
            requests.add(url);
            var object = JSON.createObjectNode();
            if (!url.endsWith("/holders")) return object.put("address_hash", ADDRESS)
                    .put("type", "ERC-20").put("total_supply", supply);
            var values = object.putArray("items");
            for (int i = 1; i <= size; i++) {
                values.addObject().put("value", Integer.toString(11-i)).putObject("address")
                        .put("hash", "0x" + String.format("%040x", i));
            }
            return object;
        });
    }

    @Test void onlyFixedEthereumEndpointReceiptsCanInformSubsequentDecisions() {
        try (var source = source(true, "200", 10)) {
            source.poll(inputs);
            source.poll(inputs);
            assertThat(requests).containsExactly("https://api.blockscout.com/1/api/v2/tokens/" + ADDRESS,
                    "https://api.blockscout.com/1/api/v2/tokens/" + ADDRESS + "/holders");
            var before = ChainCheck.assess(SYMBOL, T, inputs.mappings(), source.samples());
            assertThat(before.fields()).noneMatch(Evidence::usable);
            var after = ChainCheck.assess(SYMBOL, T.plusSeconds(1), inputs.mappings(), source.samples());
            assertThat(after.fields()).filteredOn(Evidence::usable).singleElement().satisfies(f -> {
                assertThat(f.value()).isEqualTo("27.5");
                assertThat(f.availableAt()).isEqualTo(T);
                assertThat(f.source()).isEqualTo("Blockscout");
            });
        }
    }

    @Test void noOptInNoMappingOrInjectedAddressNeverProduceRequests() {
        try (var off = source(false, "100", 10); var on = source(true, "100", 10)) {
            off.poll(inputs);
            on.poll(ResearchInputs.EMPTY);
            var fake = new Mapping(SYMBOL, "ethereum", ADDRESS + "/../../", "CONTRACT", "example",
                    T.minusSeconds(5), T.minusSeconds(2), null);
            on.poll(new Snapshot(List.of(fake), List.of(), List.of()));
            assertThat(requests).isEmpty();
        }
    }

    @Test void incompleteOrImpossibleSupplyCannotBecomeLowConcentration() {
        try (var missing = source(true, "200", 9); var impossible = source(true, "20", 10)) {
            missing.poll(inputs);
            impossible.poll(inputs);
            assertThat(missing.samples()).isEmpty();
            assertThat(impossible.samples()).isEmpty();
        }
    }
}

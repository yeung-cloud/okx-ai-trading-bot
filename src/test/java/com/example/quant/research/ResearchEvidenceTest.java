package com.example.quant.research;

import com.example.quant.news.ResearchNewsReader.Article;
import com.example.quant.research.ResearchInputs.Mapping;
import com.example.quant.research.ResearchInputs.Observation;
import com.example.quant.research.ResearchInputs.Publication;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ResearchEvidenceTest {
    static final String SYMBOL = "ABC-USDT-SWAP";
    static final String ADDRESS = "0x1111111111111111111111111111111111111111";
    static final Instant T = Instant.parse("2026-12-22T12:00:00Z");
    static final Mapping MAP = new Mapping(SYMBOL, "ethereum", ADDRESS, "CONTRACT", "registry",
            T.minusSeconds(7200), T.minusSeconds(7000), null);
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test void noTickerGuessNoFutureMappingAndNoAmbiguousContract() {
        var data = List.of(evidence("top10Pct", "15", "source", T.minusSeconds(1)));
        assertThat(ChainCheck.assess("XYZ-USDT-SWAP", T, List.of(MAP), data).status()).isEqualTo("MISSING");
        var later = new Mapping(SYMBOL, "ethereum", ADDRESS, "CONTRACT", "manual", T.minusSeconds(1), T, null);
        assertThat(ChainCheck.assess(SYMBOL, T, List.of(later), data).address()).isNull();
        var other = new Mapping(SYMBOL, "ethereum", ADDRESS.replace('1','2'), "CONTRACT", "mirror",
                T.minusSeconds(10), T.minusSeconds(9), null);
        var uncertain = ChainCheck.assess(SYMBOL, T, List.of(MAP, other), data);
        assertThat(uncertain.status()).isEqualTo("CONFLICT");
        assertThat(uncertain.fields()).allMatch(f -> f.value() == null);
        var nativeAsset = new Mapping(SYMBOL, "native", null, "NATIVE", "manual", T.minusSeconds(5), T.minusSeconds(4), null);
        assertThat(ChainCheck.assess(SYMBOL, T, List.of(nativeAsset), data).fields())
                .allMatch(f -> f.status().equals("NOT_APPLICABLE"));
    }

    @Test void separatesStaleConflictingFutureInvalidAndWrongAddressEvidence() {
        var data = List.of(evidence("top10Pct", "22", "one", T.minusSeconds(120)),
                evidence("top10Pct", "22.00", "copy", T.minusSeconds(110)),
                evidence("top10Pct", "75", "late", T.plusSeconds(1)),
                new Observation("ethereum", ADDRESS, "top10Pct", "85", "late-receipt",
                        T.minusSeconds(3), T, null),
                new Observation("ethereum", ADDRESS.replace('1','2'), "top10Pct", "90", "other-address",
                        T.minusSeconds(10), T.minusSeconds(2), null),
                evidence("top10Pct", "115", "bad-data", T.minusSeconds(2)),
                evidence("contractPermissions", "MINTABLE", "authority-a", T.minusSeconds(20)),
                evidence("contractPermissions", "RENOUNCED", "authority-b", T.minusSeconds(10)),
                evidence("developerActivity", "TRANSFER", "watcher", T.minusSeconds(90000)));
        var check = ChainCheck.assess(SYMBOL, T, List.of(MAP), data);
        assertThat(check.status()).isEqualTo("CONFLICT");
        assertThat(check.fields()).filteredOn(f -> f.field().equals("top10Pct")).singleElement().satisfies(f -> {
            assertThat(f.value()).isEqualTo("22");
            assertThat(f.status()).isEqualTo("OK");
            assertThat(f.source()).isEqualTo("copy");
            assertThat(f.availableAt()).isEqualTo(T.minusSeconds(110));
        });
        assertThat(check.fields()).filteredOn(f -> f.field().equals("contractPermissions")).singleElement()
                .satisfies(f -> { assertThat(f.status()).isEqualTo("CONFLICT"); assertThat(f.value()).isNull(); });
        assertThat(check.fields()).filteredOn(f -> f.field().equals("developerActivity")).singleElement()
                .satisfies(f -> { assertThat(f.status()).isEqualTo("STALE"); assertThat(f.value()).isNull(); });
        assertThat(JSON.valueToTree(check).toString()).doesNotContain("late-receipt", "other-address", "bad-data");
    }

    @Test void replacingOneSourceWithNewObservationDoesNotInventAConflict() {
        var data = List.of(evidence("top10Pct", "20", "local", T.minusSeconds(40)),
                evidence("top10Pct", "21", "local", T.minusSeconds(20)));
        var check = ChainCheck.assess(SYMBOL, T, List.of(MAP), data);
        assertThat(check.fields()).filteredOn(f -> f.status().equals("OK")).singleElement()
                .satisfies(f -> assertThat(f.value()).isEqualTo("21"));
        assertThat(check.fields()).filteredOn(f -> f.status().equals("MISSING")).hasSize(2);
    }

    @Test void normalizedLocalArchiveIsBoundedAndCannotBeBackfilledAfterDecision(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("observations.json");
        var file = new ResearchInputs(JSON, path.toString());
        assertThat(file.read(T).mappings()).isEmpty();
        var data = new ResearchInputs.Snapshot(List.of(MAP),
                List.of(evidence("top10Pct", "20", "local", T.minusSeconds(10))), List.of());
        Files.write(path, JSON.writeValueAsBytes(data));
        Files.setLastModifiedTime(path, FileTime.from(T.plusSeconds(10)));
        assertThat(file.read(T).mappings()).isEmpty();
        Files.setLastModifiedTime(path, FileTime.from(T.minusSeconds(5)));
        assertThat(file.read(T)).isEqualTo(data);
        Files.writeString(path, "{invalid}");
        assertThat(file.read(T.plusSeconds(20)).chain()).isEmpty();
        Files.writeString(path, " ".repeat(1024 * 1024) + JSON.writeValueAsString(data));
        Files.setLastModifiedTime(path, FileTime.from(T.minusSeconds(5)));
        assertThat(file.read(T).mappings()).isEmpty();
    }

    @Test void missingOrUnsupportedToneCannotBecomeUsableEvidenceAndStaleStoriesKeepOriginalTimes() {
        for (String tone : new String[]{null,"FAVORABLE?"}) {
            var unlabelled = story("ABC news","https://issuer.org/message",null,"ORIGINAL",tone,T.minusSeconds(120));
            var result = Narrative.assess(SYMBOL,T,List.of(),List.of(unlabelled));
            assertThat(result.independentCount()).isZero();
            assertThat(result.stories()).singleElement().satisfies(s -> {
                assertThat(s.status()).isEqualTo("MISSING");
                assertThat(s.sentiment()).isNull();
            });
        }
        var old = story("ABC news","https://issuer.org/old",null,"ORIGINAL","BEARISH",T.minusSeconds(86401));
        var expired = Narrative.assess(SYMBOL,T,List.of(),List.of(old));
        assertThat(expired.independentCount()).isZero();
        assertThat(expired.status()).isEqualTo("STALE");
        assertThat(expired.stories()).singleElement().satisfies(s -> {
            assertThat(s.observedAt()).isEqualTo(old.observedAt());
            assertThat(s.availableAt()).isEqualTo(old.availableAt());
            assertThat(s.status()).isEqualTo("STALE");
            assertThat(s.sentiment()).isNull();
        });
    }

    @Test void tenAnonymousCopiesAndTrackingParametersAreOneUnverifiedStory() {
        var rows = new ArrayList<Article>();
        for (int i = 0; i < 10; i++) rows.add(new Article("RSS", i % 2 == 0
                ? "【快讯】ABC ETF 获批！" : "ABC etf获批", "https://news" + i + ".example.org/item?token=private",
                T.minusSeconds(100 + i), T.minusSeconds(1), "BULLISH"));
        var result = Narrative.assess(SYMBOL, T, rows, List.of());
        assertThat(result.articleCount()).isEqualTo(10);
        assertThat(result.independentCount()).isZero();
        assertThat(result.stories()).singleElement().satisfies(story -> {
            assertThat(story.status()).isEqualTo("UNVERIFIED");
            assertThat(story.reposts()).isEqualTo(9);
            assertThat(story.origin()).isNull();
            assertThat(story.url()).doesNotContain("token", "private");
        });
    }

    @Test void originReferencesAreTransitiveAndUnseenRetractionsStayOutOfThePast() {
        var original = story("Original", "https://issuer.org/a", null, "ORIGINAL", "BULLISH", T.minusSeconds(90));
        var relayA = story("Relay A", "https://mirror.org/b", "https://issuer.org/a/?utm_source=xx",
                "REPOST", "BULLISH", T.minusSeconds(60));
        var relayB = story("Relay B", "https://mirror.org/c", "https://mirror.org/b",
                "REPOST", "BULLISH", T.minusSeconds(40));
        var withdrawal = story("Correction", "https://issuer.org/x", "https://mirror.org/c",
                "RETRACTED", "NEUTRAL", T.plusSeconds(1));
        var data = List.of(relayA, withdrawal, relayB, original);
        var before = Narrative.assess(SYMBOL, T, List.of(), data);
        assertThat(before.articleCount()).isEqualTo(3);
        assertThat(before.independentCount()).isOne();
        assertThat(before.stories()).singleElement().satisfies(s -> {
            assertThat(s.origin()).isEqualTo("https://issuer.org/a");
            assertThat(s.status()).isEqualTo("OK");
        });
        var after = Narrative.assess(SYMBOL, T.plusSeconds(2), List.of(), data);
        assertThat(after.independentCount()).isZero();
        assertThat(after.stories()).singleElement().satisfies(s -> assertThat(s.status()).isEqualTo("RETRACTED"));
    }

    @Test void missingOriginOrContradictoryCopiesCannotBeIndependentConfirmations() {
        var first = story("A", "https://mirror.org/one", "https://issuer.org/unseen", "REPOST", "BULLISH", T.minusSeconds(4));
        var next = story("B", "https://mirror.org/two", "https://issuer.org/unseen", "REPOST", "BEARISH", T.minusSeconds(3));
        var other = new Publication("XYZ-USDT-SWAP", "Wrong asset", "https://issuer.org/unseen", null,
                "publisher", "ORIGINAL", "BULLISH", T.minusSeconds(10), T.minusSeconds(9));
        var result = Narrative.assess(SYMBOL, T, List.of(), List.of(first, next, other));
        assertThat(result.articleCount()).isEqualTo(2);
        assertThat(result.independentCount()).isZero();
        assertThat(result.stories()).singleElement().satisfies(s -> assertThat(s.status()).isEqualTo("CONFLICT"));
    }

    @Test void headlineCorrectionWithoutSameUrlStillWithdrawsTheOriginalClaim() {
        var original = story("ABC ETF 获批", "https://issuer.org/yes", null,
                "ORIGINAL", "BULLISH", T.minusSeconds(70));
        var correction = story("【撤稿】ABC ETF 获批", "https://issuer.org/no", null,
                "ORIGINAL", "NEUTRAL", T.minusSeconds(20));
        var result = Narrative.assess(SYMBOL, T, List.of(), List.of(original, correction));
        assertThat(result.stories()).singleElement().satisfies(s -> assertThat(s.status()).isEqualTo("RETRACTED"));
        assertThat(result.independentCount()).isZero();
    }

    @Test void aTitleCannotReconstructAFalseOriginThroughAnAnonymousCopy() {
        var rumor = story("ABC listing", "https://mirror.org/id", null, "UNVERIFIED", "BULLISH", T.minusSeconds(90));
        var own = new Publication(SYMBOL, "ABC listing", "https://fake.org/id", null, "anonymous-982",
                "ORIGINAL", "BULLISH", T.minusSeconds(80), T.minusSeconds(79));
        var narrative = Narrative.assess(SYMBOL, T, List.of(), List.of(rumor, own));
        assertThat(narrative.independentCount()).isZero();
        assertThat(narrative.stories().get(0).origin()).isNull();
    }

    @Test void ambiguousMappingsRetainEachConflictingSourceWithoutSelectingAContract() {
        var other = new Mapping(SYMBOL, "ethereum", ADDRESS.replace('1','2'), "CONTRACT", "mirror",
                T.minusSeconds(10), T.minusSeconds(9), null);
        var check = ChainCheck.assess(SYMBOL, T, List.of(MAP, other), List.of());
        assertThat(check.address()).isNull();
        assertThat(check.observations()).filteredOn(f -> "CONFLICT".equals(f.status()))
                .extracting(Evidence::source).containsExactlyInAnyOrder("registry", "mirror");
    }

    private static Observation evidence(String field, String value, String source, Instant when) {
        return new Observation("ethereum", ADDRESS, field, value, source, when, when, null);
    }

    private static Publication story(String title, String url, String origin, String state, String tone, Instant at) {
        return new Publication(SYMBOL, title, url, origin, "manual", state, tone, at.minusSeconds(1), at);
    }
}

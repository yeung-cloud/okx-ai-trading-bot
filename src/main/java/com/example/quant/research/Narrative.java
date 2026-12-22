package com.example.quant.research;

import com.example.quant.news.ResearchNewsReader.Article;
import com.example.quant.research.ResearchInputs.Publication;
import java.net.URI;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.example.quant.research.ResearchInputs.validSource;
import static com.example.quant.research.ResearchInputs.visible;

/** Groups known repost chains without ever following a headline URL. Unknown origin is not corroboration. */
record Narrative(String status, int articleCount, int independentCount, List<Story> stories) {
    record Story(String id, String title, String url, String source, Instant observedAt, Instant availableAt,
                 String status, int reposts, String origin, String sentiment, List<Link> links) {}
    record Link(String source, String url, String originUrl, Instant observedAt, Instant availableAt, String status) {}
    private static final Set<String> TONES = Set.of("BULLISH", "BEARISH", "NEUTRAL");
    private static final Set<String> TYPES = Set.of("ORIGINAL", "REPOST", "UNVERIFIED", "RETRACTED", "CONFLICT");
    private static final Pattern WITHDRAWAL = Pattern.compile("撤回|撤稿|更正|辟谣|\\bretract(?:ed|ion)?\\b|\\bwithdrawn\\b|\\bcorrection\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPUTED = Pattern.compile("否认|不实|虚假|\\bden(?:y|ies|ied)\\b|\\bdebunk(?:ed)?\\b",
            Pattern.CASE_INSENSITIVE);

    static Narrative assess(String symbol, Instant at, List<Article> articles, List<Publication> local) {
        var rows = new ArrayList<Publication>();
        for (var a : articles) {
            String url = canonical(a.url());
            boolean official = "OKX".equals(a.source()) && url != null
                    && url.matches("https://(?:www\\.)?okx\\.com/(?:[a-zA-Z-]+/)?help/.+");
            add(rows, new Publication(symbol, a.title(), url, null, a.source(), official ? "ORIGINAL" : "UNVERIFIED",
                    a.sentiment(), a.publishedAt(), a.fetchedAt()), at);
        }
        for (var row : local) if (symbol.equals(row.symbol())) add(rows, row, at);
        if (rows.isEmpty()) return new Narrative("MISSING", 0, 0, List.of());
        rows.sort(Comparator.comparing(Publication::observedAt).reversed().thenComparing(Publication::title));
        boolean truncated = rows.size() > 256;
        if (truncated) rows.subList(256, rows.size()).clear();

        var parent = new int[rows.size()];
        Map<String, Integer> links = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            parent[i] = i;
            var row = rows.get(i);
            String titleKey = normalized(row.title());
            if (!titleKey.isEmpty()) connect(parent, links, "title:" + titleKey, i);
            if (row.url() != null) connect(parent, links, row.url(), i);
            if (row.originUrl() != null) connect(parent, links, row.originUrl(), i);
        }
        var groups = new LinkedHashMap<Integer, List<Publication>>();
        for (int i = 0; i < rows.size(); i++) {
            groups.computeIfAbsent(root(parent, i), k -> new ArrayList<>()).add(rows.get(i));
        }
        var stories = new ArrayList<Story>();
        var sources = new HashSet<String>();
        for (var group : groups.values()) {
            if (stories.size() == 16) { truncated = true; break; }
            Story story = story(group, "N" + (stories.size() + 1));
            stories.add(story);
            if ("OK".equals(story.status())) {
                sources.add(URI.create(story.origin()).getHost().replaceFirst("^www\\.", ""));
            }
        }
        String state = truncated ? "TRUNCATED"
                : stories.stream().anyMatch(s -> s.status().equals("RETRACTED")) ? "RETRACTED"
                : stories.stream().anyMatch(s -> s.status().equals("CONFLICT")) ? "CONFLICT"
                : stories.stream().allMatch(s -> s.status().equals("STALE")) ? "STALE"
                : stories.stream().allMatch(s -> s.status().equals("MISSING")) ? "MISSING"
                : sources.isEmpty() ? "UNVERIFIED"
                : stories.stream().anyMatch(s -> !s.status().equals("OK")) ? "PARTIAL" : "OK";
        return new Narrative(state, rows.size(), truncated ? 0 : sources.size(), List.copyOf(stories));
    }

    private static void add(List<Publication> rows, Publication p, Instant at) {
        if (!visible(p.observedAt(), p.availableAt(), at)
                || p.title() == null || p.title().isBlank() || p.title().length() > 512
                || p.status() == null || !TYPES.contains(p.status())) return;
        String title = p.title().replaceAll("[\\p{Cntrl}\\p{Cf}<>]", " ").strip();
        if (title.isEmpty()
                || title.matches("(?i).*(?:bearer |api[_ -]?key|token=|sk-[a-z0-9]{10,}).*")) return;
        String state = WITHDRAWAL.matcher(title).find() ? "RETRACTED"
                : DISPUTED.matcher(title).find() ? "CONFLICT" : p.status();
        String url = canonical(p.url());
        String origin = canonical(p.originUrl());
        if (normalized(title).isEmpty() && url == null && origin == null) return;
        boolean sourceKnown = validSource(p.source())
                && !p.source().matches("(?i)(?:unknown|anon(?:ymous)?|匿名|未知|不详)(?:[. _-]?[0-9]+)?");
        if ("ORIGINAL".equals(state) && (url == null || !sourceKnown
                || p.originUrl() != null && !p.originUrl().isBlank() && !url.equals(origin))) state = "UNVERIFIED";
        String sentiment = p.sentiment() != null && TONES.contains(p.sentiment()) ? p.sentiment() : null;
        if (p.observedAt().isBefore(at.minusSeconds(86400))) {
            state = "STALE";
            sentiment = null;
        }
        rows.add(new Publication(p.symbol(), title, url, origin, sourceKnown ? p.source() : "UNKNOWN", state,
                sentiment, p.observedAt(), p.availableAt()));
    }

    private static Story story(List<Publication> rows, String id) {
        var originals = rows.stream().filter(p -> "ORIGINAL".equals(p.status())).toList();
        var primary = originals.isEmpty() ? rows.stream().filter(p -> !"STALE".equals(p.status()))
                .reduce((a,b) -> b).orElse(rows.get(0)) : originals.get(originals.size() - 1);
        boolean revoked = rows.stream().anyMatch(p -> "RETRACTED".equals(p.status()));
        boolean contradiction = rows.stream().anyMatch(p -> "CONFLICT".equals(p.status()))
                || rows.stream().map(Publication::sentiment).filter(t -> t != null && !"NEUTRAL".equals(t))
                .distinct().count() > 1;
        String state = revoked ? "RETRACTED" : contradiction ? "CONFLICT"
                : "STALE".equals(primary.status()) ? "STALE" : originals.isEmpty() ? "UNVERIFIED"
                : primary.sentiment() == null ? "MISSING" : "OK";
        var trace = rows.stream().limit(8).map(p -> new Link(p.source(), p.url(), p.originUrl(),
                p.observedAt(), p.availableAt(), p.status())).toList();
        return new Story(id, primary.title(), primary.url(), primary.source(), primary.observedAt(),
                rows.stream().map(Publication::availableAt).max(Comparator.naturalOrder()).orElseThrow(),
                state, rows.size() - 1, originals.isEmpty() ? null : primary.url(),
                "OK".equals(state) ? primary.sentiment() : null, trace);
    }

    private static int root(int[] parent, int i) {
        while (parent[i] != i) i = parent[i];
        return i;
    }

    private static void connect(int[] parent, Map<String, Integer> index, String key, int i) {
        Integer earlier = index.putIfAbsent(key, i);
        if (earlier != null) parent[root(parent, i)] = root(parent, earlier);
    }

    private static String normalized(String title) {
        return Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{Nd}]", "")
                .replaceFirst("^(?:快讯|转载|转发|突发|更正|撤稿|辟谣|撤回|breakingnews|breaking|repost|retraction|correction|rt)+", "");
    }

    private static String canonical(String value) {
        if (value == null || value.length() > 2048) return null;
        try {
            URI u = URI.create(value.strip()).normalize();
            if (u.getHost() == null || u.getUserInfo() != null || u.getPort() != -1
                    || !("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))) return null;
            String host = u.getHost().toLowerCase(Locale.ROOT);
            String path = u.getRawPath().replaceFirst("/+$", "");
            if (!host.matches("[a-z0-9.-]+\\.[a-z]{2,}") || path.isBlank() || path.length() > 320
                    || path.matches("(?i).*(?:token[=/]|key[=/]|sk-[a-z0-9]{10,}).*")) return null;
            // Never propagate credentials, fragments or query parameters to reports or model input.
            return u.getScheme().toLowerCase(Locale.ROOT) + "://" + host + path;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}

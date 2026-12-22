package com.example.quant.research;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.UserLlmProfileEntity;
import com.example.quant.ai.UserLlmProfileRepository;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.research.ResearchAnalyst.Opinion;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** No global AI configuration, provider fallback, tool binding or source-discovery capability. */
@Component
final class ResearchModel implements AutoCloseable {
    private record Grant(String owner, String venue, Long profileId, String model) {}
    private static final Set<String> HOSTS = Set.of("api.openai.com", "api.moonshot.cn",
            "api.moonshot.ai", "api.deepseek.com");
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.example.quant.latency.ExecutionPulse pulse;
    @jakarta.annotation.PostConstruct
    void watch() { if (pulse != null) pulse.watch("research_model",executor); }
    private final AiAnalysisService ai;
    private final UserLlmProfileService profiles;
    private final UserLlmProfileRepository active;
    private final ObjectMapper json;
    private final List<Grant> grants;
    private final Duration timeout;
    private final ThreadPoolExecutor executor = ResearchWorkers.single("research-model");
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task, "research-deadline");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    ResearchModel(AiAnalysisService ai, UserLlmProfileService profiles, UserLlmProfileRepository active,
                  ObjectMapper json, @Value("${quant.research.ai-enabled:false}") boolean enabled,
                  @Value("${quant.research.ai-grants:[]}") String grants) {
        this(ai, profiles, active, json, enabled, grants, Duration.ofSeconds(8));
    }

    ResearchModel(AiAnalysisService ai, UserLlmProfileService profiles, UserLlmProfileRepository active,
                  ObjectMapper json, boolean enabled, String grants, Duration timeout) {
        this.ai = ai;
        this.profiles = profiles;
        this.active = active;
        this.json = json;
        this.grants = enabled ? grants(json, grants) : List.of();
        this.timeout = timeout;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    private static List<Grant> grants(ObjectMapper json, String raw) {
        if (raw == null || raw.length() > 32768) return List.of();
        try {
            Grant[] parsed = ResearchInputs.strictReader(json, Grant[].class).readValue(raw);
            return List.of(parsed);
        } catch (IOException | RuntimeException ignored) { return List.of(); }
    }

    private Grant grant(String owner, String venue) {
        if (owner == null || owner.isBlank() || !owner.equals(owner.trim())
                || OkxCredentialStore.SYSTEM_USER.equalsIgnoreCase(owner)
                || !("DEMO".equals(venue) || "LIVE".equals(venue))) return null;
        var matches = grants.stream().filter(g -> owner.equals(g.owner()) && venue.equals(g.venue())).toList();
        if (matches.size() != 1) return null;
        var g = matches.get(0);
        return g.profileId() != null && g.profileId() > 0 && g.model() != null
                && g.model().matches("[a-zA-Z0-9_.:-]{1,80}")
                && !g.model().matches("(?i).*(?:sk-|token|secret|bearer|api[_-]?key).*") ? g : null;
    }

    String fallback(String owner, String venue, ResearchCase c, Instant now) {
        if (grant(owner, venue) == null) return "DISABLED";
        if (c.asOf().isAfter(now) || c.asOf().isBefore(now.minusSeconds(45))) return "EXPIRED";
        if (c.evidence().stream().noneMatch(f -> f.usable() && !"D1".equals(f.id()) && !"D2".equals(f.id())))
            return "UNAVAILABLE";
        return null;
    }

    void submit(String owner, String venue, ResearchCase c, Consumer<Opinion> complete) {
        var g = grant(owner, venue);
        if (g == null) return;
        // Only one active and one queued task. No future is joined by the polling or scheduling thread.
        final long enqueued = System.nanoTime();
        var task = new FutureTask<Opinion>(() -> evaluate(g, c)) {
            private volatile ScheduledFuture<?> timer;
            private volatile String cancelled = "TIMEOUT";

            void dispatch() {
                try {
                    timer = deadlines.schedule(() -> cancel(true), timeout.toMillis(), TimeUnit.MILLISECONDS);
                    executor.execute(this);
                } catch (RejectedExecutionException busy) {
                    cancelled = "RATE_LIMITED";
                    cancel(false);
                }
            }

            @Override protected void done() {
                if (timer != null) timer.cancel(false);
                Opinion opinion;
                try {
                    // FutureTask invokes done only after a terminal transition, including cancellation.
                    opinion = isCancelled() ? ResearchAnalyst.rules(c, cancelled, g.model()) : get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    opinion = ResearchAnalyst.rules(c, "UNAVAILABLE", g.model());
                } catch (ExecutionException failed) {
                    opinion = ResearchAnalyst.rules(c, "UNAVAILABLE", g.model());
                }
                if (pulse != null) {
                    pulse.measureFor(owner,"ai_research",System.nanoTime()-enqueued);
                    if ("TIMEOUT".equals(opinion.status())) pulse.countFor(owner,"ai_research_timeout");
                    if ("RATE_LIMITED".equals(opinion.status())) pulse.countFor(owner,"ai_research_overflow");
                }
                complete.accept(opinion);
            }
        };
        task.dispatch();
    }

    private Opinion evaluate(Grant g, ResearchCase c) {
        try {
            var rows = active.findAllByUserNameAndActiveTrue(g.owner());
            if (rows.size() != 1 || !authorized(rows.get(0), g)) return ResearchAnalyst.rules(c, "UNAVAILABLE", null);
            var revision = rows.get(0).getUpdatedAt();
            // Pin a non-null profile ID. A previously active profile must never silently become the payer.
            var runtime = profiles.resolveRuntimeConfig(g.owner(), g.profileId()).orElse(null);
            if (runtime == null || !g.model().equals(runtime.modelName()) || !rows.get(0).getBaseUrl().equals(runtime.baseUrl())
                    || runtime.apiKey() == null || runtime.apiKey().isBlank()) {
                return ResearchAnalyst.rules(c, "UNAVAILABLE", null);
            }
            var confirmed = active.findAllByUserNameAndActiveTrue(g.owner());
            if (confirmed.size() != 1 || !authorized(confirmed.get(0), g)
                    || !java.util.Objects.equals(revision, confirmed.get(0).getUpdatedAt())
                    || !runtime.baseUrl().equals(confirmed.get(0).getBaseUrl())
                    || Thread.currentThread().isInterrupted()) return ResearchAnalyst.rules(c, "UNAVAILABLE", null);
            var answer = ai.completeResearchJson(runtime, ResearchAnalyst.SYSTEM, ResearchAnalyst.prompt(c, json));
            return ResearchAnalyst.validate(c, g.model(), answer);
        } catch (AiAnalysisService.InvalidAiResponse invalid) {
            return ResearchAnalyst.rules(c, "INVALID", g.model());
        } catch (RuntimeException ignored) {
            return ResearchAnalyst.rules(c, "UNAVAILABLE", g.model());
        }
    }

    private static boolean authorized(UserLlmProfileEntity p, Grant g) {
        if (!p.isActive() || !g.owner().equals(p.getUserName()) || !g.profileId().equals(p.getId())
                || !g.model().equals(p.getModelName()) || !"OPENAI_COMPATIBLE".equals(p.getProviderType())
                || p.getBaseUrl() == null) return false;
        URI u = URI.create(p.getBaseUrl());
        return "https".equals(u.getScheme()) && u.getHost() != null && HOSTS.contains(u.getHost())
                && u.getUserInfo() == null && u.getPort() == -1 && u.getQuery() == null && u.getFragment() == null
                && Set.of("", "/", "/v1", "/v1/", "/v1/chat/completions").contains(u.getRawPath());
    }

    @PreDestroy @Override public void close() {
        executor.shutdownNow();
        deadlines.shutdownNow();
    }
}

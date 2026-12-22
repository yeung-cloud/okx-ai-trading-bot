package com.example.quant.controller;

import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.agent.journal.DecisionReview;
import com.example.quant.agent.journal.JournalReportSource;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.crypto.scout.MarketScout;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** All queries use local committed observations. No refresh, decision, model call or exchange call on a GET. */
@RestController
@RequestMapping("/api/quant/research")
public class QuantResearchController {
    private final DecisionJournal journal;
    private final MarketScout scout;
    private final DecisionReview review;
    private final JournalReportSource reports;

    public QuantResearchController(DecisionJournal journal, MarketScout scout, DecisionReview review,
                                   JournalReportSource reports) {
        this.journal = journal;
        this.scout = scout;
        this.review = review;
        this.reports = reports;
    }

    public record Radar(MarketScout.Frame frame, List<MarketScout.Summary> history) {}
    public record Decisions(List<DecisionJournal.Event> events, Map<Long, JsonNode> reports, Long before) {}

    @GetMapping("/radar")
    public Radar radar(@RequestParam(required = false) String scanId) {
        signedIn();
        return new Radar(scout.frame(filter(scanId, 128)), scout.recent(60));
    }

    @GetMapping("/decisions")
    public Decisions decisions(@RequestParam(required = false) String decisionId,
                               @RequestParam(required = false) String symbol,
                               @RequestParam(required = false) String stage,
                               @RequestParam(required = false) Long before,
                               @RequestParam(defaultValue = "40") int limit) {
        signedIn();
        int count = Math.max(1, Math.min(limit, 100));
        var events = journal.search(filter(decisionId, 128), filter(symbol, 64), filter(stage, 32), before, count + 1);
        var page = events.stream().limit(count).toList();
        var ids = page.stream().map(DecisionJournal.Event::id).toList();
        return new Decisions(page, ids.isEmpty() ? Map.of() : reports.forEvents(ids),
                events.size() > count ? ids.get(ids.size() - 1) : null);
    }

    @GetMapping("/analytics")
    public DecisionReview.Summary analytics(@RequestParam(required = false) String symbol,
                                            @RequestParam(defaultValue = "80") int limit) {
        signedIn();
        return review.analyze(filter(symbol, 64), limit, Instant.now());
    }

    @GetMapping("/replay")
    public DecisionReview.Replay replay(@RequestParam String decisionId) {
        signedIn();
        String id = filter(decisionId, 128);
        if (id == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return review.replay(id, Instant.now());
    }

    private static void signedIn() {
        if (AuthUserContext.currentUsername().isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    static String filter(String value, int limit) {
        if (value == null || value.isBlank()) return null;
        if (value.length() > limit || value.chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return value.trim();
    }
}

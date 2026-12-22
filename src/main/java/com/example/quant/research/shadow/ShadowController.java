package com.example.quant.research.shadow;

import com.example.quant.agent.journal.JournalReportSource;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.research.shadow.ShadowAnalysis.*;
import com.example.quant.research.shadow.flow.FlowSnapshot;
import com.example.quant.research.shadow.flow.ShadowFlowService;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** No refresh, prediction, AI call or exchange query on a dashboard request. */
@RestController
public class ShadowController {
    private final ShadowRepository store;
    private final ShadowWorker worker;
    private final ShadowFlowService flow;
    private final JournalReportSource reports;
    private final Clock clock;

    @Autowired
    ShadowController(ShadowRepository store,ShadowWorker worker,ShadowFlowService flow,JournalReportSource reports) {
        this(store,worker,flow,reports,Clock.systemUTC());
    }

    ShadowController(ShadowRepository store,ShadowWorker worker,ShadowFlowService flow,
                     JournalReportSource reports,Clock clock) {
        this.store = store;
        this.worker = worker;
        this.flow = flow;
        this.reports = reports;
        this.clock = clock;
    }

    public record Dashboard(String version,String mode,boolean ordersEnabled,String venue,Instant asOf,String status,
                            List<FlowSnapshot> markets,List<ShadowRow> rows,ShadowPortfolio.Result portfolio,
                            Summary summary,boolean truncated) {}

    @GetMapping(value="/api/quant/research/shadow",params="marketsOnly=true")
    public Dashboard markets(@RequestParam(required=false) String symbol) {
        return dashboard(symbol,null,0,true);
    }

    @GetMapping("/api/quant/research/shadow")
    public Dashboard shadow(@RequestParam(required=false) String symbol,
                            @RequestParam(required=false) String decisionId,
                            @RequestParam(defaultValue="80") int limit) {
        return dashboard(symbol,decisionId,limit,false);
    }

    private Dashboard dashboard(String symbol, String decisionId, int limit, boolean marketsOnly) {
        String owner = AuthUserContext.currentUsername().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        String selected = filter(symbol,64);
        int size = Math.min(200,Math.max(1,limit));
        var markets = flow.current();
        Instant now = clock.instant();
        var visible = markets.values().stream().filter(f -> store.venue().equals(f.venue())
                && !f.asOf().isAfter(now) && (selected==null || selected.equals(f.symbol())))
                .sorted(Comparator.comparingInt((FlowSnapshot f) -> priority(f.symbol()))
                        .thenComparing(FlowSnapshot::symbol)).toList();
        String status = worker.status();
        if (marketsOnly) return new Dashboard(ShadowRepository.VERSION,"SHADOW",false,store.venue(),now,status,
                visible,List.of(),ShadowPortfolio.calculate(List.of(),now),ShadowAnalysis.summary(List.of()),false);
        long errors = store.errors();
        List<ShadowRepository.Stored> page;
        try {
            page = store.recent(owner,selected,filter(decisionId,128),size+1).stream()
                    .filter(s -> !s.prediction().generatedAt().isAfter(now) && !s.input().asOf().isAfter(now)).toList();
        } catch (org.springframework.dao.DataAccessException | IllegalStateException unavailable) {
            status = "DEGRADED";
            page = List.of();
        }
        List<ShadowRow> rows = new ArrayList<>();
        List<ShadowPortfolio.Sample> positions = new ArrayList<>();
        Map<Long,JsonNode> opinions;
        try { opinions = reports.forEvents(page.stream().limit(size).map(s -> s.input().eventId()).toList()); }
        catch (org.springframework.dao.DataAccessException missing) { status="DEGRADED"; opinions=Map.of(); }
        for (var saved:page.subList(0,Math.min(size,page.size()))) {
            var in = saved.input();
            var known = saved.labels().stream().filter(l -> l.availableAt()!=null && !l.availableAt().isAfter(now)).toList();
            var row = ShadowAnalysis.row(in,saved.prediction(),opinion(saved,opinions.get(in.eventId()),now),known);
            rows.add(row);
            var primary = row.comparisons().stream().filter(c -> c.minutes()==30).findFirst().orElseThrow();
            positions.add(new ShadowPortfolio.Sample(in.symbol(),in.programSide(),in.asOf(),primary.moveBps()));
        }
        if (store.errors()!=errors) status="DEGRADED";
        return new Dashboard(ShadowRepository.VERSION,"SHADOW",false,store.venue(),now,status,visible,List.copyOf(rows),
                ShadowPortfolio.calculate(positions,now),ShadowAnalysis.summary(rows),page.size()>size);
    }

    private static String filter(String raw,int length) {
        if (raw==null || raw.isBlank()) return null;
        if (raw.length()>length || raw.chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return raw.trim();
    }

    private static int priority(String symbol) {
        return "BTC-USDT-SWAP".equals(symbol) ? 0 : "ETH-USDT-SWAP".equals(symbol) ? 1 : 2;
    }

    private static Ai opinion(ShadowRepository.Stored saved,JsonNode report,Instant now) {
        if (report==null || !report.isObject()) return null;
        var input = saved.input();
        try {
            Instant generated = Instant.parse(report.path("generatedAt").asText(""));
            if (generated.isBefore(saved.observed()) || generated.isAfter(now)
                    || !Instant.parse(report.path("asOf").asText("")).equals(input.asOf())
                    || !input.symbol().equals(report.path("symbol").asText())
                    || !input.stage().equals(report.path("stage").asText())
                    || !input.programSide().equals(report.path("programDirection").asText())
                    || !saved.rule().equals(report.path("ruleVersion").asText())) return null;
            JsonNode ai = report.path("ai");
            String status = ai.path("status").asText("UNAVAILABLE");
            if (!"VALID".equals(status)) return new Ai(status,null,null,null,generated);
            if (!"AI".equals(report.path("mode").asText())) return null;
            String direction = ai.path("direction").asText("");
            if (!Set.of("LONG","SHORT","NEUTRAL","FLAT").contains(direction)) return null;
            String stance = "NEUTRAL".equals(direction) || "FLAT".equals(direction) ? "ABSTAIN"
                    : input.programSide().equals(direction) ? "AGREE" : "DISSENT";
            return new Ai(status,direction,stance,ai.path("counterargument").asText(null),generated);
        } catch (DateTimeException invalid) { return null; }
    }
}

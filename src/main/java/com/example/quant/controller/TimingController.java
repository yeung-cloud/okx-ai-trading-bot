package com.example.quant.controller;

import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.agent.journal.ExecutionReceipts;
import com.example.quant.agent.journal.FillJournalRelay;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.ExecutionTelemetry.Dashboard;
import com.example.quant.latency.ExecutionTelemetry.Trace;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Reads only committed local data. This endpoint never polls the venue or initiates recovery. */
@RestController
public class TimingController {
    private final ExecutionTelemetry telemetry;
    private final DecisionJournal journal;
    private final FillJournalRelay fills;
    private final TerminalController terminal;

    public TimingController(ExecutionTelemetry telemetry, DecisionJournal journal, FillJournalRelay fills,
                            TerminalController terminal) {
        this.telemetry = telemetry;
        this.journal = journal;
        this.fills = fills;
        this.terminal = terminal;
    }

    @GetMapping("/api/quant/research/latency")
    public Dashboard latency(@RequestParam(required = false) String decisionId) {
        String owner = AuthUserContext.currentUsername().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var snapshot = telemetry.snapshot(owner,QuantResearchController.filter(decisionId,128));
        String engine = "UNKNOWN";
        String protection = "UNKNOWN";
        try {
            var state = terminal.status();
            if (!owner.equals(state.username()) || !snapshot.venue().equals(state.mode().name()))
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            engine = state.engine();
            var alerts = state.alerts();
            if (alerts.stream().anyMatch(s -> "PROTECTION_ATTENTION".equals(s) || "PROTECTION_UNVERIFIED".equals(s)
                    || "UNMANAGED".equals(s) || "UNKNOWN_ORDER".equals(s))) protection = "DEGRADED";
            else if (alerts.contains("PROTECTION_STALE")) protection = "STALE";
            else if (alerts.contains("PROTECTION_UNKNOWN")) protection = "UNKNOWN";
            else protection = state.holding() > 0 ? "ACTIVE" : "READY";
        } catch (org.springframework.dao.DataAccessException unavailable) {
            telemetry.count("terminal_unavailable");
        }
        var list = snapshot.traces();
        var duplicates = java.util.OptionalLong.empty();
        if (!list.isEmpty()) {
            try {
                if (!fills.pending()) {
                    var related = journal.related(list.stream().map(Trace::decisionId).distinct().toList());
                    if (related.size() <= 5000) {
                        duplicates = ExecutionReceipts.duplicateOrders(list, related);
                        list = withReceipts(list,related);
                    } else telemetry.count("fill_window_incomplete");
                }
            } catch (org.springframework.dao.DataAccessException unavailable) {
                telemetry.count("fill_window_unavailable");
            }
        }
        return telemetry.report(snapshot,engine,protection,list,duplicates);
    }

    static List<Trace> withReceipts(List<Trace> list,List<DecisionJournal.Event> related) {
        Map<String,List<DecisionJournal.Event>> byDecision = related.stream()
                .collect(Collectors.groupingBy(DecisionJournal.Event::decisionId));
        return list.stream().map(t -> ExecutionReceipts.attach(t,byDecision.get(t.decisionId()))).toList();
    }
}

package com.example.quant.research;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.agent.journal.JournalReportSource;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.research.ResearchAnalyst.Opinion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class ResearchStore implements JournalReportSource {
    record Work(String owner, Event event) {}
    private record Report(Instant generatedAt, Instant asOf, String symbol, String stage, String programDirection,
                          String ruleVersion, String quality, String mode, ChainCheck chain,
                          Narrative narrative, List<Evidence> evidence, Opinion ai) {}
    private final JdbcTemplate db;
    private final String venue;
    private final ObjectReader reader;
    private final ObjectWriter writer;

    ResearchStore(JdbcTemplate db, TradingProperties trading, ObjectMapper json) {
        this.db = db;
        this.venue = trading.mode().name();
        this.reader = ResearchInputs.strictReader(json, JsonNode.class)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.writer = json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    String venue() { return venue; }

    @Override public Map<Long, JsonNode> forEvents(List<Long> ids) {
        var owner = AuthUserContext.currentUsername().orElse(null);
        if (owner == null || ids == null || ids.isEmpty()) return Map.of();
        if (ids.size() > 500) throw new IllegalArgumentException("RESEARCH_WINDOW_TOO_LARGE");
        var args = new ArrayList<Object>(List.of(owner, venue));
        args.addAll(ids);
        String marks = String.join(",", Collections.nCopies(ids.size(), "?"));
        var result = new LinkedHashMap<Long, JsonNode>();
        db.query("""
                SELECT r.event_id, r.owner_name, r.venue, e.owner_name, e.venue, r.payload
                FROM quant_research_report r JOIN quant_decision_event e
                ON e.id=r.event_id AND e.owner_name=r.owner_name AND e.venue=r.venue
                WHERE r.owner_name=? AND r.venue=? AND r.payload IS NOT NULL AND r.event_id IN (
                """ + marks + ")", rs -> {
            // SQL collations can be case or accent insensitive. Require exact matches on both sides.
            if (owner.equals(rs.getString(2)) && venue.equals(rs.getString(3))
                    && owner.equals(rs.getString(4)) && venue.equals(rs.getString(5))) {
                JsonNode report = parse(rs.getString(6));
                if (report != null && report.isObject()) result.put(rs.getLong(1), report);
            }
        }, args.toArray());
        return result;
    }

    // Give fresh entries and holding reviews first access to a scarce per-owner model slot.
    // This bounded pass never moves the FIFO cursor or displaces all rejected observations.
    List<Work> urgent(Instant now) {
        return pending(0, now, true);
    }

    List<Work> pending(long after, Instant now) {
        return pending(after, now, false);
    }

    private List<Work> pending(long after, Instant now, boolean urgent) {
        String tail = urgent
            ? " AND e.stage <> 'REJECTED' AND e.observed_at>=? ORDER BY e.observed_at DESC, e.id LIMIT 8"
            : " ORDER BY e.id LIMIT 24";
        Object[] args = urgent
            ? new Object[]{after, venue, Timestamp.from(now), Timestamp.from(now.minusSeconds(45))}
            : new Object[]{after, venue, Timestamp.from(now)};
        return db.query("""
                SELECT e.id, e.owner_name, e.decision_id, e.scan_id, e.inst_id, e.direction, e.stage,
                       e.reference_price, e.rule_version, e.observed_at, e.facts, e.venue
                FROM quant_decision_event e
                WHERE e.id>? AND e.venue=? AND e.observed_at<? AND e.reference_price>0
                  AND e.inst_id IS NOT NULL AND e.direction IN ('LONG','SHORT','long','short')
                  AND e.stage IN ('PREPARED','PAPER_ENTRY','PAPER','HOLD_REVIEW','REJECTED')
                  AND NOT EXISTS (SELECT 1 FROM quant_research_report r
                     WHERE r.owner_name=e.owner_name AND r.venue=e.venue AND r.event_id=e.id)
                """ + tail, (rs, n) -> {
            if (!venue.equals(rs.getString(12))) return null;
            return new Work(rs.getString(2), new Event(rs.getLong(1), rs.getString(3), rs.getString(4), null,
                    rs.getString(5), rs.getString(6), rs.getString(7), null, rs.getBigDecimal(8), rs.getString(9),
                    rs.getTimestamp(10).toInstant(), parse(rs.getString(11))));
        }, args).stream().filter(java.util.Objects::nonNull).toList();
    }

    /** An invalid source is marked once, with no visible report or model claim. */
    void skip(Work work, Instant now) {
        insert(work, now, null, null);
    }

    /** A durable rules report and any model reservation are committed in one insert before dispatch. */
    Long start(Work work, ResearchCase c, Instant now, String fallbackStatus) {
        Long window = fallbackStatus == null ? Math.floorDiv(now.getEpochSecond(), 60) : null;
        var rules = ResearchAnalyst.rules(c, fallbackStatus == null ? "UNAVAILABLE" : fallbackStatus, null);
        if (insert(work, now, window, report(c, now, rules))) return window;
        if (window != null) {
            // An owner can have other events in this minute. An existing report remains immutable.
            insert(work, now, null, report(c, now, ResearchAnalyst.rules(c, "RATE_LIMITED", null)));
        }
        return null;
    }

    private boolean insert(Work work, Instant now, Long window, String payload) {
        try {
            return db.update("""
                    INSERT INTO quant_research_report(owner_name,venue,event_id,generated_at,model_window,finished,payload)
                    VALUES(?,?,?,?,?,?,?)
                    """, work.owner(), venue, work.event().id(), Timestamp.from(now),
                    window, window == null, payload) == 1;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    void complete(String owner, long eventId, long window, ResearchCase c, Instant now, Opinion opinion) {
        db.update("""
                UPDATE quant_research_report SET payload=?,generated_at=?,finished=TRUE
                WHERE owner_name=? AND venue=? AND event_id=? AND model_window=? AND finished=FALSE
                """, report(c, now, opinion), Timestamp.from(now), owner, venue, eventId, window);
    }

    private String report(ResearchCase c, Instant now, Opinion opinion) {
        var report = new Report(now, c.asOf(), c.symbol(), c.stage(), c.programDirection(), c.ruleVersion(),
                c.quality(), "VALID".equals(opinion.status()) ? "AI" : "RULES", c.chain(), c.narrative(),
                c.evidence(), opinion);
        try { return writer.writeValueAsString(report); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("Invalid report"); }
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.length() > 524288) return null;
        try { return reader.readValue(raw); }
        catch (JsonProcessingException invalid) { return null; }
    }
}

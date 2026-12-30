package com.example.quant.research.shadow;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.config.TradingProperties;
import com.example.quant.research.shadow.ShadowAnalysis.Input;
import com.example.quant.research.shadow.ShadowAnalysis.Label;
import com.example.quant.research.shadow.ShadowAnalysis.Prediction;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Only the asynchronous consumer writes here. An immutable prediction and its later labels have separate lifecycles. */
@Repository
class ShadowRepository {
    static final String VERSION = "shadow-v2";
    record Candidate(String owner, Event event) {}
    record Stored(String owner, Instant observed, String rule, java.math.BigDecimal reference, Input input, Prediction prediction,
                  List<Label> labels, int revision) {}
    record Training(Input input, Label label) {}
    private final JdbcTemplate db;
    private final String venue;
    private final ObjectWriter writer;
    private final ObjectReader facts;
    private final ObjectReader inputs;
    private final ObjectReader outputs;
    private final ObjectReader labels;
    private final java.util.concurrent.atomic.AtomicLong invalidRows = new java.util.concurrent.atomic.AtomicLong();
    long errors() { return invalidRows.get(); }

    ShadowRepository(JdbcTemplate db, ObjectMapper json, TradingProperties properties) {
        this.db = db;
        venue = properties.mode().name();
        writer = json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        facts = json.readerFor(JsonNode.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        inputs = json.readerFor(Input.class);
        outputs = json.readerFor(Prediction.class);
        labels = json.readerFor(Label[].class);
    }

    String venue() { return venue; }

    private static final String PENDING = """
                  FROM quant_decision_event e
                 WHERE e.id>? AND e.venue=? AND e.observed_at<? AND e.reference_price>0
                   AND e.inst_id IS NOT NULL AND e.direction IN ('LONG','SHORT','long','short')
                   AND e.stage IN ('PREPARED','PAPER_ENTRY','PAPER','HOLD_REVIEW','REJECTED')
                   AND NOT EXISTS (SELECT 1 FROM quant_shadow_journal s WHERE s.event_id=e.id)
                """;

    int backlog(Instant now) {
        var at = Timestamp.from(now);
        Long count = db.queryForObject("SELECT (SELECT COUNT(*) " + PENDING + ") + "
                + "(SELECT COUNT(*) FROM quant_shadow_journal WHERE venue=? AND research_version=? AND due_at<=?)",
                Long.class, 0L, venue, at, venue, VERSION, at);
        return count == null ? 0 : Math.toIntExact(count);
    }

    List<Candidate> pending(long after, Instant now, boolean fresh) {
        var query = """
                SELECT e.id,e.owner_name,e.venue,e.decision_id,e.inst_id,e.direction,e.stage,e.reference_price,
                       e.rule_version,e.observed_at,e.facts
                """ + PENDING + (fresh ? " AND e.observed_at>=? ORDER BY e.observed_at DESC,e.id LIMIT 16"
                             : " ORDER BY e.id LIMIT 32");
        var args = new ArrayList<Object>(List.of(after,venue,Timestamp.from(now)));
        if (fresh) args.add(Timestamp.from(now.minusSeconds(60)));
        return db.query(query,(rs,index) -> {
            if (!venue.equals(rs.getString("venue"))) return null;
            JsonNode signal;
            try { signal = facts.readValue(rs.getString("facts")); }
            catch (JsonProcessingException malformed) { signal = null; }
            return new Candidate(rs.getString("owner_name"), new Event(rs.getLong("id"),rs.getString("decision_id"),
                    null,null,rs.getString("inst_id"),rs.getString("direction"),rs.getString("stage"),null,
                    rs.getBigDecimal("reference_price"),rs.getString("rule_version"),
                    rs.getTimestamp("observed_at").toInstant(),signal));
        },args.toArray()).stream().filter(Objects::nonNull).toList();
    }

    void record(Candidate work, Input input, Prediction prediction, Instant generated) {
        var e = work.event();
        var at = input == null ? e.at() : input.asOf();
        try {
            int rows = db.update("""
                    INSERT INTO quant_shadow_journal(event_id,owner_name,venue,decision_id,inst_id,strategy_version,
                    research_version,observed_at,as_of,generated_at,reference_price,input_json,prediction_json,labels_json,due_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,e.id(),work.owner(),venue,e.decisionId(),e.symbol(),e.version(),VERSION,Timestamp.from(e.at()),
                    Timestamp.from(at),Timestamp.from(generated),
                    input == null ? null : com.example.quant.agent.journal.DecisionReview.reference(e),encode(input),encode(prediction),"[]",
                    input == null ? null : Timestamp.from(at.plusSeconds(900)));
            if (rows != 1) throw new IllegalStateException("SHADOW_INSERT_UNCONFIRMED");
        } catch (DuplicateKeyException peer) {
            // Another instance won the unique event. Never overwrite an earlier forecast.
        }
    }

    List<Stored> due(Instant now) {
        var broken = new ArrayList<Long>();
        var available = db.query("""
                SELECT * FROM quant_shadow_journal
                 WHERE venue=? AND research_version=? AND due_at<=?
                 ORDER BY due_at,event_id LIMIT 48
                """,(rs,n) -> {
            Stored item = decode(rs,n);
            if (item==null && venue.equals(rs.getString("venue")) && VERSION.equals(rs.getString("research_version")))
                broken.add(rs.getLong("event_id"));
            return item;
        },venue,VERSION,Timestamp.from(now)).stream().filter(Objects::nonNull).toList();
        // Move corrupt work behind healthy rows. Keep the original payload for diagnosis and later repair.
        if (!broken.isEmpty()) {
            var args = new ArrayList<Object>(List.of(Timestamp.from(now.plusSeconds(300)),venue,VERSION,Timestamp.from(now)));
            args.addAll(broken);
            db.update("UPDATE quant_shadow_journal SET due_at=? WHERE venue=? AND research_version=? AND due_at<=?"
                    + " AND event_id IN (" + String.join(",",Collections.nCopies(broken.size(),"?")) + ")",args.toArray());
        }
        return available;
    }

    boolean complete(Stored row,List<Label> next,Instant due,Instant now) {
        // Store a training watermark only when a 30m outcome actually became available to this worker.
        boolean learn = next.stream().anyMatch(l -> l.minutes()==30 && "AVAILABLE".equals(l.status()));
        return db.update("""
                UPDATE quant_shadow_journal SET labels_json=?,due_at=?,revision=revision+1,
                       learned_at=COALESCE(learned_at,?)
                 WHERE event_id=? AND owner_name=? AND venue=? AND research_version=? AND revision=?
                """,encode(next),due==null ? null : Timestamp.from(due),learn ? Timestamp.from(now.plusNanos((1000-now.getNano()%1000)%1000)) : null,
                row.input().eventId(),row.owner(),venue,VERSION,row.revision())==1;
    }

    List<Stored> recent(String owner, String symbol, String decision, int limit) {
        var query = new StringBuilder("""
                SELECT * FROM quant_shadow_journal
                WHERE owner_name=? AND venue=? AND research_version=? AND input_json IS NOT NULL
                """);
        var args = new ArrayList<Object>(List.of(owner,venue,VERSION));
        if (symbol != null) { query.append(" AND inst_id=?"); args.add(symbol); }
        if (decision != null) { query.append(" AND decision_id=?"); args.add(decision); }
        int maximum = Math.min(201,Math.max(1,limit));
        args.add(maximum+64);
        return db.query(query.append(" ORDER BY as_of DESC,event_id DESC LIMIT ?").toString(),this::decode,args.toArray())
                .stream().filter(Objects::nonNull).filter(r -> owner.equals(r.owner())
                        && (symbol == null || symbol.equals(r.input().symbol()))
                        && (decision == null || decision.equals(r.input().decisionId()))).limit(maximum).toList();
    }

    /** Bounded cold restore or an incremental update since the previous inference. */
    List<Training> training(String owner,String symbol,Instant from,Instant asOf) {
        var query = """
                SELECT owner_name,venue,inst_id,event_id,input_json,labels_json,learned_at
                  FROM quant_shadow_journal
                 WHERE owner_name=? AND venue=? AND inst_id=? AND research_version=? AND learned_at<?
                """ + (from==null ? "" : " AND learned_at>=?")
                     + " ORDER BY learned_at DESC,as_of DESC,event_id DESC LIMIT 1536";
        var args = new ArrayList<Object>(List.of(owner,venue,symbol,VERSION,Timestamp.from(asOf)));
        if (from != null) args.add(Timestamp.from(from));
        var rows = db.query(query,(rs,index) -> {
            if (!owner.equals(rs.getString(1)) || !venue.equals(rs.getString(2)) || !symbol.equals(rs.getString(3)))
                return null;
            try {
                String rawInput = rs.getString(5);
                String rawLabels = rs.getString(6);
                Timestamp learnedTs = rs.getTimestamp(7);
                if (rawInput == null || rawLabels == null || learnedTs == null) {
                    invalidRows.incrementAndGet();
                    return null;
                }
                Input input = inputs.readValue(rawInput);
                Label[] outcomes = labels.readValue(rawLabels);
                Instant known = learnedTs.toInstant();
                if (!known.isBefore(asOf)) return null;
                if (input == null || outcomes == null || input.flow() == null
                        || !symbol.equals(input.symbol()) || !venue.equals(input.flow().venue())
                        || input.eventId() != rs.getLong(4)) {
                    invalidRows.incrementAndGet();
                    return null;
                }
                Label valid = ShadowAnalysis.trainingLabel(input, Arrays.asList(outcomes), known);
                if (valid != null) return new Training(input, valid);
                invalidRows.incrementAndGet();
            } catch (JsonProcessingException | IllegalArgumentException malformed) {
                invalidRows.incrementAndGet();
            }
            return null;
        },args.toArray());
        return rows.stream().filter(Objects::nonNull)
                .sorted(Comparator.comparing((Training item) -> item.label().availableAt())
                        .thenComparing(item -> item.input().asOf())
                        .thenComparing(item -> item.input().eventId())).toList();
    }

    private Stored decode(ResultSet rs,int index) throws SQLException {
        if (!venue.equals(rs.getString("venue")) || !VERSION.equals(rs.getString("research_version"))) return null;
        try {
            String rawInput = rs.getString("input_json");
            String rawPrediction = rs.getString("prediction_json");
            String rawLabels = rs.getString("labels_json");
            Timestamp observedTs = rs.getTimestamp("observed_at");
            if (rawInput == null || rawPrediction == null || rawLabels == null || observedTs == null) {
                invalidRows.incrementAndGet();
                return null;
            }
            Input in = inputs.readValue(rawInput);
            if (in == null || in.flow() == null || in.decisionId() == null || in.eventId() != rs.getLong("event_id")
                    || !in.decisionId().equals(rs.getString("decision_id"))
                    || !Objects.equals(in.symbol(), rs.getString("inst_id"))
                    || !venue.equals(in.flow().venue())) {
                invalidRows.incrementAndGet();
                return null;
            }
            Prediction prediction = outputs.readValue(rawPrediction);
            if (prediction == null || prediction.generatedAt() == null || prediction.forecast() == null
                    || prediction.edge() == null || prediction.edge().longSide() == null
                    || prediction.edge().shortSide() == null)
                throw new IllegalArgumentException("INCOMPLETE_PREDICTION");
            Label[] published = labels.readValue(rawLabels);
            if (published == null) throw new IllegalArgumentException("INCOMPLETE_LABELS");
            for (Label item : published) {
                if (item == null) throw new IllegalArgumentException("INCOMPLETE_LABELS");
            }
            return new Stored(rs.getString("owner_name"), observedTs.toInstant(),
                    rs.getString("strategy_version"), rs.getBigDecimal("reference_price"), in, prediction,
                    List.of(published), rs.getInt("revision"));
        } catch (JsonProcessingException | IllegalArgumentException malformed) {
            invalidRows.incrementAndGet();
            return null;
        }
    }

    private String encode(Object value) {
        try { return value == null ? null : writer.writeValueAsString(value); }
        catch (JsonProcessingException invalid) { throw new IllegalArgumentException("SHADOW_RESULT_INVALID",invalid); }
    }
}

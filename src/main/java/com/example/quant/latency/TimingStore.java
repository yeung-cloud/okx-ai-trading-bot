package com.example.quant.latency;

import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Optional diagnostics. Trading and protection never call this repository. */
@Repository
public class TimingStore {
    private final JdbcTemplate db;
    private final String venue;
    private final ObjectReader reader;
    private final ObjectWriter writer;

    public TimingStore(JdbcTemplate db, ObjectMapper mapper, TradingProperties properties) {
        this.db = db;
        this.venue = properties.mode().name();
        reader = mapper.readerFor(ExecutionTelemetry.Trace.class);
        writer = mapper.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    void save(String owner, ExecutionTelemetry.Trace trace) {
        if (!venue.equals(trace.venue())) throw new IllegalArgumentException("TIMING_MODE");
        try {
            db.update("""
                    INSERT INTO quant_execution_timing(signal_id,owner_name,venue,decision_id,observed_at,payload)
                    VALUES(?,?,?,?,?,?)
                    """, trace.signalId(), owner, venue, trace.decisionId(),
                    Timestamp.from(trace.timestamps().getOrDefault("signalDetectedAt", Instant.now())),
                    writer.writeValueAsString(trace));
        } catch (DuplicateKeyException replay) {
            if (!recent(owner,trace.decisionId()).contains(trace)) throw replay;
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("TIMING_PAYLOAD", invalid);
        }
    }

    List<ExecutionTelemetry.Trace> recent(String owner, String decision) {
        Object[] values = decision == null ? new Object[]{owner,venue} : new Object[]{owner,venue,decision};
        return db.query("""
                SELECT owner_name,venue,decision_id,payload FROM quant_execution_timing
                WHERE owner_name=? AND venue=?
                """ + (decision == null ? "" : " AND decision_id=?")
                + " ORDER BY observed_at DESC,signal_id DESC LIMIT 100", (rs,n) -> {
            if (!owner.equals(rs.getString(1)) || !venue.equals(rs.getString(2))
                    || decision != null && !decision.equals(rs.getString(3))) return null;
            try {
                ExecutionTelemetry.Trace row = reader.readValue(rs.getString(4));
                return venue.equals(row.venue()) && rs.getString(3).equals(row.decisionId()) ? row : null;
            } catch (JsonProcessingException invalid) { return null; }
        },values).stream().filter(java.util.Objects::nonNull).toList();
    }
}

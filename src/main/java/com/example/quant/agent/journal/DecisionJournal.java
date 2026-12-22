package com.example.quant.agent.journal;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.agent.platform.AgentRunEntity;
import com.example.quant.agent.platform.AgentRunStep;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Each entry receipt is committed separately from a possibly rolling-back caller. */
@Service
public final class DecisionJournal {
    public static final String VERSION = "program-v1";
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DecisionJournal.class);
    private final JdbcTemplate db;
    private final TransactionTemplate independent;
    private final ObjectMapper mapper;
    private final String venue;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.quant.latency.ExecutionPulse pulse;
    private record Retry(String stage,Runnable work) {}
    private final ArrayBlockingQueue<Retry> compensation = new ArrayBlockingQueue<>(512);

    // Holding reviews have a separate bounded queue. A stalled database cannot defer a stop.
    private final Map<Long, Instant> holdingWindows = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor reviews = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), r -> {
                var t = new Thread(r, "holding-review-queue");
                t.setDaemon(true);
                return t;
            });

    private final ThreadPoolExecutor receipts = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(256), r -> {
                var t = new Thread(r, "journal-receipts");
                t.setDaemon(true);
                return t;
            });

    @jakarta.annotation.PostConstruct
    void watch() {
        if (pulse != null) {
            pulse.watch("journal",receipts);
            pulse.watch("holding_reviews",reviews);
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        reviews.shutdown();
        receipts.shutdown();
        if (!compensation.isEmpty()) LOG.error("Journal compensation outstanding count={}",compensation.size());
    }

    public DecisionJournal(JdbcTemplate db, PlatformTransactionManager tx, ObjectMapper mapper,
                           TradingProperties trading) {
        this.db = db;
        this.mapper = mapper;
        this.venue = trading.mode().name();
        independent = new TransactionTemplate(tx);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setTimeout(3);
    }

    public record Event(long id, String decisionId, String scanId, Long agentId, String symbol, String direction,
                        String stage, String reason, BigDecimal price, String version, Instant at, JsonNode facts) {
        /** A queued journal write may be seconds later than the actual observation. Never extend that window. */
        public Instant observationTime() {
            if (at == null || facts == null) return null;
            var raw = "HOLD_REVIEW".equals(stage()) ? facts().path("at") : facts().at("/signal/at");
            if (raw.isMissingNode()) return at();
            try {
                Instant instant;
                if (raw.isNumber()) {
                    var value = raw.decimalValue();
                    // Decimal JSON readers can remove trailing zeros, including whole seconds (negative scale).
                    if (value.scale() < -18 || value.scale() > 9 || value.precision() > 27) return null;
                    instant = Instant.ofEpochSecond(value.toBigInteger().longValueExact(),
                            value.remainder(BigDecimal.ONE).movePointRight(9).longValueExact());
                } else instant = Instant.parse(raw.asText());
                return instant.isAfter(at()) ? null : instant;
            } catch (ArithmeticException | DateTimeException invalid) { return null; }
        }
    }

    public List<Event> timeline(String decision, int limit) {
        return search(decision, null, null, null, limit);
    }

    public List<Event> search(String decision, String symbol, String stage, Long before, int limit) {
        var args = new java.util.ArrayList<Object>(List.of(owner(), venue));
        var sql = new StringBuilder("SELECT * FROM quant_decision_event WHERE owner_name=? AND venue=?");
        if (decision != null) { sql.append(" AND decision_id=?"); args.add(decision); }
        if (symbol != null) { sql.append(" AND inst_id=?"); args.add(symbol); }
        if (stage != null) { sql.append(" AND stage=?"); args.add(stage); }
        if (before != null) { sql.append(" AND id<?"); args.add(before); }
        args.add(Math.max(1, Math.min(limit, 500)));
        return db.query(sql.append(" ORDER BY id DESC LIMIT ?").toString(), this::event, args.toArray()).stream()
                .filter(java.util.Objects::nonNull).filter(e -> decision == null || decision.equals(e.decisionId())).toList();
    }

    public List<Event> related(List<String> ids) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > 100) throw new IllegalArgumentException("DECISION_WINDOW_TOO_LARGE");
        var args = new java.util.ArrayList<Object>(List.of(owner(), venue));
        args.addAll(ids);
        String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        return db.query("SELECT * FROM quant_decision_event WHERE owner_name=? AND venue=? AND decision_id IN ("
                + marks + ") ORDER BY id DESC LIMIT 5001", this::event, args.toArray()).stream()
                .filter(java.util.Objects::nonNull).filter(e -> ids.contains(e.decisionId())).toList();
    }

    private Event event(java.sql.ResultSet rs, int index) throws java.sql.SQLException {
        // Database collations may ignore punctuation, case or accents. Recheck the exact account before decoding.
        if (!owner().equals(rs.getString("owner_name")) || !venue.equals(rs.getString("venue"))) return null;
        return new Event(rs.getLong("id"), rs.getString("decision_id"),
                rs.getString("scan_id"), rs.getObject("agent_id", Long.class), rs.getString("inst_id"),
                rs.getString("direction"), rs.getString("stage"), rs.getString("reason_code"),
                rs.getBigDecimal("reference_price"), rs.getString("rule_version"),
                rs.getTimestamp("observed_at").toInstant(), read(rs.getString("facts")));
    }

    public void prepare(String id, String symbol, String side, Long agent, String scan, Map<String, ?> facts) {
        if (id == null || id.isBlank() || symbol == null || symbol.isBlank()
                || !("LONG".equals(side) || "SHORT".equals(side)) || facts.isEmpty()) {
            throw new IllegalStateException("JOURNAL_INVALID_INTENT");
        }
        DecisionTrace.link(id);
        var trace = DecisionTrace.current();
        var intent = new LinkedHashMap<String, Object>(facts);
        if (trace != null && !trace.signal().isEmpty()) intent.put("signal", trace.signal());
        critical(() -> {
            String linkedScan = trace == null ? scan : trace.scan();
            Long linkedAgent = agent == null && trace != null ? trace.agent() : agent;
            // Manual confirmation is a second HTTP request. Only inherit research metadata, never sizing inputs.
            if (trace == null && agent == null && intent.get("pendingId") != null) {
                for (var selection : search(id, symbol, "PASSED", null, 20)) {
                    if (!symbol.equals(selection.symbol()) || !side.equals(selection.direction())
                            || !"MANUAL_ORDER_CREATED".equals(selection.facts().path("decision").asText())
                            || !intent.get("pendingId").toString().equals(selection.facts().path("pendingId").asText())) continue;
                    linkedAgent = selection.agentId();
                    linkedScan = selection.scanId();
                    intent.put("signal", selection.facts().path("signal"));
                    break;
                }
            }
            write(owner(), id, linkedScan, linkedAgent, symbol, side, "PREPARED", null, price(intent), intent, null);
        });
    }

    /** Reuse the already verified intent link on failure, without a second lookup after a timeout. */
    public java.util.function.Consumer<String> leverage(String id, Map<String, String> payload) {
        String principal = owner();
        String symbol = payload.get("instId");
        var verified = new java.util.concurrent.atomic.AtomicReference<Link>();
        critical(() -> {
            Link link = prepared(id, symbol);
            write(principal, id, link.scan(), link.agent(), symbol, link.direction(), "LEVERAGE",
                    null, null, fields("leverage", payload.get("lever"), "marginMode", payload.get("mgnMode")), null);
            verified.set(link);
        });
        Link link = verified.get();
        return code -> observe(principal, id, link.scan(), link.agent(), symbol, link.direction(), "REJECTED",
                code, null, Map.of("phase", "SET_LEVERAGE", "orderSent", false));
    }

    /** A capability for this exact durable approval. Never reopen an ID once transport may have run. */
    public final class Submission {
        private final String attempt = "permit:" + java.util.UUID.randomUUID();
        private final String principal, id, symbol;
        private Link link;
        private boolean sent,withdrawn;

        private Submission(String principal, String id, String symbol) {
            this.principal=principal;
            this.id=id;
            this.symbol=symbol;
        }

        public synchronized void sending() {
            if (withdrawn) throw new IllegalStateException("JOURNAL_APPROVAL_WITHDRAWN");
            sent=true;
        }

        public synchronized boolean abandon(String code) {
            if (sent || withdrawn) return false;
            withdrawn=true;
            critical(() -> {
                if (!principal.equals(owner())) throw new IllegalStateException("JOURNAL_OWNER_CHANGED");
                int rows = db.update("""
                        UPDATE quant_decision_event SET submission_id=NULL
                         WHERE owner_name=? AND venue=? AND inst_id=? AND decision_id=? AND submission_id=?
                           AND execution_key=? AND stage='AUTHORIZED'
                        """, principal,venue,symbol,id,id,attempt);
                if (rows != 1) throw new IllegalStateException("JOURNAL_APPROVAL_CHANGED");
                write(principal,id,link.scan(),link.agent(),symbol,link.direction(),"REJECTED",code,null,
                        Map.of("attempt",attempt,"sent",false),null);
            });
            return true;
        }
    }

    /** The unique submission column is populated only for the final send gate. */
    public Submission authorize(Map<String, Object> payload, Map<String, ?> risk) {
        String id = (String) payload.get("clOrdId");
        String symbol = (String) payload.get("instId");
        Submission permit = new Submission(owner(),id,symbol);
        critical(() -> {
            Link link = prepared(id, symbol);
            if (risk == null || risk.isEmpty()
                    || !("LONG".equals(link.direction()) ? "buy" : "sell").equals(payload.get("side")))
                throw new IllegalStateException("JOURNAL_INTENT_MISMATCH");
            BigDecimal limit = risk.get("orderPrice") == null ? null : new BigDecimal(risk.get("orderPrice").toString());
            var receipt = new LinkedHashMap<String,Object>(risk);
            var submittedOrder = new LinkedHashMap<String,String>();
            for (String key : List.of("instId","clOrdId","side","posSide","ordType","tdMode","sz","px"))
                if (payload.get(key) != null) submittedOrder.put(key,payload.get(key).toString());
            receipt.put("submittedOrder", submittedOrder);
            receipt.put("attempt",permit.attempt);
            permit.link=link;
            write(owner(), id, link.scan(), link.agent(), symbol, link.direction(), "AUTHORIZED", null,
                    limit != null && limit.signum() > 0 ? limit : price(risk), receipt, id,permit.attempt);
        });
        return permit;
    }

    /** Use the irreversibly authorized size and position mode even if current instrument rules have changed. */
    public Map<String,Object> submittedOrder(String id, String symbol, String pending) {
        List<Event> entries;
        try {
            entries = search(id, symbol, "AUTHORIZED", null, 1);
        } catch (org.springframework.dao.DataAccessException ex) {
            // A journal outage cannot disable reconciliation from the persisted pending-order snapshot.
            LOG.warn("Entry receipt unavailable for reconciliation cause={}", ex.getClass().getSimpleName());
            return Map.of();
        }
        if (entries.isEmpty()) return Map.of();
        var event = entries.get(0);
        if (!symbol.equals(event.symbol()) || !pending.equals(event.facts().path("pendingId").asText()))
            throw new IllegalStateException("ORDER_RECEIPT_CONFLICT");
        var wire = event.facts().path("submittedOrder");
        if (wire.isMissingNode()) return Map.of();
        var values = new LinkedHashMap<String,Object>();
        wire.fields().forEachRemaining(e -> values.put(e.getKey(), e.getValue().asText()));
        if (!symbol.equals(values.get("instId")) || !id.equals(values.get("clOrdId"))
                || !values.keySet().containsAll(List.of("side","sz","tdMode","ordType")))
            throw new IllegalStateException("ORDER_RECEIPT_INCOMPLETE");
        return Map.copyOf(values);
    }

    private record Link(String scan, Long agent, String direction) {}
    private Link prepared(String id, String symbol) {
        return db.query("""
                SELECT scan_id, agent_id, direction, owner_name, venue, decision_id, inst_id FROM quant_decision_event
                WHERE owner_name=? AND venue=? AND decision_id=? AND inst_id=? AND stage='PREPARED'
                ORDER BY id DESC LIMIT 1
                """, (rs, n) -> owner().equals(rs.getString(4)) && venue.equals(rs.getString(5))
                        && rs.getString(6).equals(id) && rs.getString(7).equals(symbol)
                        ? new Link(rs.getString(1), rs.getObject(2, Long.class), rs.getString(3)) : null,
                owner(), venue, id, symbol).stream().filter(java.util.Objects::nonNull).findFirst()
                .orElseThrow(() -> new IllegalStateException("JOURNAL_INTENT_MISSING"));
    }

    private void critical(Runnable write) {
        long started = System.nanoTime();
        try {
            independent.executeWithoutResult(status -> write.run());
            com.example.quant.latency.ExecutionSpan.committed(System.nanoTime()-started);
        } catch (IllegalStateException ex) {
            com.example.quant.latency.ExecutionSpan.finish("REJECTED","JOURNAL_COMMIT_FAILED");
            if (ex.getMessage() != null && ex.getMessage().startsWith("JOURNAL_")) throw ex;
            throw new IllegalStateException("JOURNAL_COMMIT_FAILED", ex);
        } catch (RuntimeException ex) {
            com.example.quant.latency.ExecutionSpan.finish("REJECTED","JOURNAL_COMMIT_FAILED");
            throw new IllegalStateException("JOURNAL_COMMIT_FAILED", ex);
        }
    }

    /** Facts after the send boundary can never turn an acknowledged order into a retry. */
    public void observe(String owner, String id, String scan, Long agent, String symbol, String side, String stage,
                        String reason, BigDecimal price, Map<String, ?> facts) {
        if (owner == null || owner.isBlank()) return;
        Instant observed = Instant.now();
        // Acknowledgements and position notifications sit between execution and the first protective
        // order. Keep their original receipt time without waiting behind an unavailable journal.
        // PREPARED / LEVERAGE / AUTHORIZED always use the synchronous critical path above.
        var snapshot = facts == null ? Map.<String,Object>of() : new LinkedHashMap<>(facts);
        String decision = id == null ? UUID.randomUUID().toString() : id;
        String execution = "note-" + UUID.randomUUID();
        Runnable record = () -> {
            try {
                independent.executeWithoutResult(status -> writeAt(observed,owner,decision,scan,agent,symbol,side,
                        stage,reason,price,snapshot,null,execution));
            } catch (org.springframework.dao.DuplicateKeyException prior) {
                if (!published(owner,symbol,decision,stage,execution)) throw prior;
            }
        };
        if ("ACK".equals(stage) || "EXCHANGE_REJECTED".equals(stage)
                || "UNKNOWN".equals(stage) || "POSITION_OPEN".equals(stage)) {
            enqueue(stage,record);
        } else if ("REJECTED".equals(stage)) {
            DecisionTrace.afterDecision(() -> attempt(stage,record));
        } else attempt(stage,record);
    }

    private void attempt(String stage,Runnable record) {
        try { record.run(); }
        catch (RuntimeException incomplete) { retry(stage,record); }
    }

    private void enqueue(String stage,Runnable record) {
        try { receipts.execute(() -> attempt(stage,record)); }
        catch (java.util.concurrent.RejectedExecutionException full) { retry(stage,record); }
    }

    private void retry(String stage,Runnable record) {
        if (pulse!=null) pulse.count("journal_retry");
        if (!compensation.offer(new Retry(stage,record))) {
            if (pulse!=null) pulse.count("journal_unpersisted");
            LOG.error("Journal compensation exhausted, reconcile from the trading ledger stage={}",stage);
        } else LOG.warn("Journal observation pending retry stage={}",stage);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=2000,initialDelay=2000)
    void compensate() {
        if (pulse!=null) {
            pulse.queue("journal_retry",0,compensation.size(),512);
        }
        int count = Math.min(16,compensation.size());
        for (int i=0;i<count;i++) {
            var next = compensation.poll();
            if (next!=null) enqueue(next.stage(),next.work());
        }
    }

    public void filters(String owner, String scan, Long agent, String mode,
                        Map<com.example.quant.crypto.dto.ContractCandidate, String> reasons) {
        if (owner == null || owner.isBlank() || reasons.isEmpty()) return;
        var observed = Instant.now();
        var batch = new java.util.ArrayList<>(new LinkedHashMap<>(reasons).entrySet());
        for (int i=0;i<batch.size();i+=32) {
            var portion = List.copyOf(batch.subList(i,Math.min(batch.size(),i+32)));
            String key = "filter-" + UUID.randomUUID();
            DecisionTrace.afterDecision(() -> attempt("REJECTED",() -> {
                var first = portion.get(0).getKey();
                try {
                    // A batch is atomic. One key per row makes an uncertain commit safe to retry.
                    var values = portion.stream().map(row -> DecisionTrace.facts(row.getKey(),observed)).toList();
                    independent.executeWithoutResult(status -> {
                        for (int n=0;n<portion.size();n++) {
                            var candidate = portion.get(n).getKey();
                            var signal = values.get(n);
                            writeAt(observed,owner,key+"-"+n,scan,agent,candidate.instId(),(String)signal.get("candidate"),
                                    "REJECTED",portion.get(n).getValue(),candidate.lastPrice(),
                                    fields("signal",signal,"runMode",mode,"filter",true),null,key+"-"+n);
                        }
                    });
                } catch (org.springframework.dao.DuplicateKeyException prior) {
                    if (!published(owner,first.instId(),key+"-0","REJECTED",key+"-0")) throw prior;
                }
            }));
        }
    }

    public void agentRun(AgentRunEntity run, String reason, List<AgentRunStep> steps) {
        if (run == null) return;
        var trace = DecisionTrace.current();
        Map<String, ?> signal = trace == null ? Map.of() : trace.signal();
        String action = java.util.Objects.toString(run.getDecision(), "UNKNOWN");
        String stage = "CLOSED".equals(action) ? "CLOSED"
                : "PAPER_TRADE".equals(action) || "PAPER".equals(run.getRunMode()) && action.startsWith("OPEN_") ? "PAPER"
                : action.startsWith("OPEN_") ? "OPEN"
                : action.contains("PENDING") || action.contains("UNKNOWN") ? "PENDING"
                : action.contains("EXECUTED") || action.contains("CREATED") ? "PASSED" : "REJECTED";
        String direction = run.getSelectedDirection() == null ? (String) signal.get("candidate")
                : run.getSelectedDirection().toUpperCase(java.util.Locale.ROOT);
        observe(run.getUserName(), trace == null ? null : trace.id(), run.getScanRunId(), run.getAgentId(),
                run.getSelectedInstId() == null ? (String) signal.get("symbol") : run.getSelectedInstId(), direction, stage, reason == null ? action : reason, price(signal),
                fields("runId", run.getId(), "pendingId", trace == null ? null : trace.pendingId(), "agentVersion", run.getAgentVersionNo(), "runMode", run.getRunMode(),
                        "decision", action, "latencyMs", run.getElapsedMs(), "signal", signal,
                        "steps", steps.stream().map(step -> fields("stage", step.stage(),
                                "status", step.status(), "latencyMs", step.elapsedMs())).toList()));
    }

    public record Holding(String owner, String mode, Long trade, Long agent, String entryId, String symbol,
                          String side, Instant at, BigDecimal entry, BigDecimal stop, BigDecimal price, BigDecimal pnlR) {}

    public void holding(Holding sample) {
        if (sample.trade() == null || sample.at() == null || sample.pnlR().signum() >= 0) return;
        Instant prior = holdingWindows.get(sample.trade());
        if (prior != null && sample.at().isBefore(prior.plusSeconds(300))) return;
        afterCommit(() -> {
            try {
                if (holdingWindows.size() > 1024)
                    holdingWindows.values().removeIf(at -> at.isBefore(sample.at().minusSeconds(3600)));
                reviews.execute(() -> recordHolding(sample));
                holdingWindows.put(sample.trade(), sample.at());
            } catch (RuntimeException ex) {
                LOG.warn("Holding review skipped cause={}", ex.getClass().getSimpleName());
            }
        });
    }

    void recordHolding(Holding s) {
        if (s.owner() == null || s.side() == null || !(venue.equals(s.mode()) || "PAPER".equals(s.mode()))) return;
        String id = "hold-" + s.trade() + "-" + Math.floorDiv(s.at().getEpochSecond(), 300);
        try {
            independent.executeWithoutResult(status -> write(s.owner(), id, null, s.agent(), s.symbol(),
                    s.side().toUpperCase(java.util.Locale.ROOT), "HOLD_REVIEW", "UNREALIZED_LOSS", s.price(),
                    fields("at", s.at(), "runMode", s.mode(), "tradeId", s.trade(), "entryId", s.entryId(),
                            "entry", s.entry(), "stop", s.stop(), "price", s.price(), "pnlR", s.pnlR()), null, id));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            // A restart cannot turn one five-minute holding interval into two independent observations.
        } catch (RuntimeException ex) {
            LOG.warn("Holding review unavailable cause={}", ex.getClass().getSimpleName());
        }
    }

    public record Settlement(String owner, String mode, String pending, String symbol, Instant closed,
                             BigDecimal net, BigDecimal price, BigDecimal fee, BigDecimal funding) {}

    public record Position(String owner, String mode, String id, String scan, Long agent, String symbol,
                           String side, String stage, Instant at, BigDecimal price, Map<String,?> facts) {}

    public String venue() { return venue; }

    public String encode(Object value) {
        try {
            return mapper.writer().without(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(value);
        } catch (JsonProcessingException | RuntimeException ex) {
            LOG.warn("Position journal serialization unavailable cause={}", ex.getClass().getSimpleName());
            return null;
        }
    }

    public void position(Position event) {
        afterCommit(() -> {
            if ("POSITION_OPEN".equals(event.stage())) {
                try {
                    receipts.execute(() -> publishPosition(event));
                } catch (java.util.concurrent.RejectedExecutionException full) {
                    LOG.warn("Position observation queued on its ledger row");
                }
            } else publishPosition(event);
        });
    }

    boolean redeliver(String owner, String symbol, String sourceId, String type, String body) {
        try {
            if ("settlement".equals(type)) {
                var s = mapper.readValue(body, Settlement.class);
                return owner.equals(s.owner()) && symbol.equals(s.symbol()) && sourceId.equals(s.pending())
                        && publishSettlement(s);
            }
            var p = mapper.readerFor(Position.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .<Position>readValue(body);
            boolean opening = "POSITION_OPEN".equals(p.stage()) || "PAPER_ENTRY".equals(p.stage());
            return owner.equals(p.owner()) && symbol.equals(p.symbol()) && sourceId.equals(p.id())
                    && opening == "open".equals(type) && publishPosition(p);
        } catch (JsonProcessingException | RuntimeException ex) {
            LOG.warn("Invalid position receipt type={} cause={}",type,ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean publishPosition(Position event) {
        if (!venue.equals(event.mode()) || event.id() == null || event.id().isBlank()
                || !List.of("POSITION_OPEN","PAPER_ENTRY","PAPER_EXIT","EXIT").contains(event.stage())) return false;
        String key = "position/" + event.stage() + "/" + event.id();
        try {
            independent.executeWithoutResult(status -> {
                if (!published(event.owner(),event.symbol(),event.id(),event.stage(),key))
                    writeAt(event.at(),event.owner(),event.id(),event.scan(),event.agent(),event.symbol(),event.side(),
                            event.stage(),null,event.price(),event.facts(),null,key);
            });
            return true;
        } catch (RuntimeException ex) {
            LOG.warn("Position journal delivery pending cause={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    /** Link only fully reconciled settlements from this account to a matching pre-trade authorization. */
    public void settle(Settlement s) {
        afterCommit(() -> publishSettlement(s));
    }

    private boolean publishSettlement(Settlement s) {
        if (!venue.equals(s.mode()) || s.pending() == null || s.net() == null || s.funding() == null) return false;
        try {
            independent.executeWithoutResult(status -> {
                var auth = approval(s.owner(), s.symbol(), null, s.pending());
                String key = "exit/" + s.pending();
                if (auth == null || published(s.owner(),s.symbol(),auth.id(),"EXIT",key)) return;
                write(s.owner(), auth.id(), auth.scan(), auth.agent(), s.symbol(), auth.direction(), "EXIT",
                        "RECONCILED", s.price(), fields("pendingId", s.pending(), "closedAt", s.closed(),
                                "netPnl", s.net(), "fee", s.fee(), "funding", s.funding()), null, key);
            });
            return true;
        } catch (RuntimeException ex) {
            LOG.warn("Settlement journal delivery pending cause={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private boolean published(String owner, String symbol, String id, String stage, String key) {
        return db.query("""
                SELECT owner_name,venue,inst_id,decision_id,stage,execution_key FROM quant_decision_event
                WHERE owner_name=? AND venue=? AND execution_key=?
                """, (rs,n) -> owner.equals(rs.getString(1)) && venue.equals(rs.getString(2))
                        && java.util.Objects.equals(symbol,rs.getString(3)) && id.equals(rs.getString(4))
                        && stage.equals(rs.getString(5)) && key.equals(rs.getString(6)), owner,venue,key)
                .stream().anyMatch(Boolean.TRUE::equals);
    }

    public record Fill(String owner, String mode, String client, String symbol, String order, String trade,
                       String side, String level, BigDecimal price, BigDecimal size, BigDecimal fee,
                       String currency, Instant executed, BigDecimal reference, String pending) {}

    /** For immediate callers the fill cannot become visible until its source transaction commits. */
    public void fill(Fill fill) {
        afterCommit(() -> publish(fill));
    }

    /** The relay clears its marker only after durable insertion or proof of the identical execution. */
    boolean publish(Fill fill) {
        if (!venue.equals(fill.mode()) || fill.owner() == null || fill.owner().isBlank() || fill.symbol() == null
                || fill.order() == null || fill.order().isBlank() || fill.trade() == null || fill.trade().isBlank()
                || fill.price() == null || fill.price().signum() <= 0 || fill.size() == null || fill.size().signum() <= 0)
            return false;
        try {
            independent.executeWithoutResult(status -> recordFill(fill));
            return true;
        } catch (org.springframework.dao.DuplicateKeyException replay) {
            return db.query("""
                    SELECT owner_name, reference_price, facts FROM quant_decision_event
                     WHERE owner_name=? AND venue=? AND execution_key=? AND stage='FILL'
                    """, (rs, n) -> {
                var facts = read(rs.getString(3));
                return fill.owner().equals(rs.getString(1)) && fill.price().compareTo(rs.getBigDecimal(2)) == 0
                        && fill.order().equals(facts.path("exchangeOrderId").asText())
                        && fill.trade().equals(facts.path("exchangeTradeId").asText())
                        && fill.size().compareTo(facts.path("size").decimalValue()) == 0;
            }, fill.owner(), venue, fill.symbol() + "/" + fill.trade()).stream().anyMatch(Boolean.TRUE::equals);
        } catch (RuntimeException ex) {
            LOG.warn("Journal fill unavailable cause={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    public static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }

    private record Authorization(String scan, Long agent, String direction, BigDecimal reference, Instant at, String id) {}

    private Authorization approval(String owner, String symbol, String id, String pending) {
        return db.query("""
                SELECT scan_id, agent_id, direction, reference_price, observed_at, decision_id, owner_name, venue, inst_id,
                       submission_id, pending_ref FROM quant_decision_event
                WHERE owner_name=? AND venue=? AND inst_id=? AND stage='AUTHORIZED'
                  AND (submission_id=? OR pending_ref=?) ORDER BY id DESC LIMIT 1
                """, (rs, n) -> owner.equals(rs.getString(7)) && venue.equals(rs.getString(8))
                        && symbol.equals(rs.getString(9)) && (id != null && id.equals(rs.getString(10))
                        || pending != null && pending.equals(rs.getString(11)))
                        ? new Authorization(rs.getString(1), rs.getObject(2, Long.class), rs.getString(3),
                                rs.getBigDecimal(4), rs.getTimestamp(5).toInstant(), rs.getString(6)) : null,
                owner, venue, symbol, id, pending)
                .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    private void recordFill(Fill fill) {
        String id = fill.client() == null || fill.client().isBlank() ? "order-" + fill.order() : fill.client();
        var auth = approval(fill.owner(), fill.symbol(), id, fill.pending());
        boolean entry = "ENTRY".equalsIgnoreCase(fill.level());
        BigDecimal reference = auth != null && entry ? auth.reference() : fill.reference();
        Long latency = auth == null || !entry || fill.executed() == null || fill.executed().isBefore(auth.at()) ? null
                : java.time.Duration.between(auth.at(), fill.executed()).toMillis();
        var facts = fields("exchangeOrderId", fill.order(), "exchangeTradeId", fill.trade(), "level", fill.level(),
                "side", fill.side(), "size", fill.size(), "fee", fill.fee(), "feeCurrency", fill.currency(),
                "executedAt", fill.executed(), "pendingId", fill.pending(), "expectedPrice", reference,
                "adverseBps", adverseBps(fill.side(), reference, fill.price()), "latencyMs", latency);
        write(fill.owner(), auth == null ? id : auth.id(), auth == null ? null : auth.scan(), auth == null ? null : auth.agent(), fill.symbol(),
                auth == null ? null : auth.direction(), "FILL", null, fill.price(), facts, null,
                fill.symbol() + "/" + fill.trade());
    }

    static BigDecimal adverseBps(String side, BigDecimal reference, BigDecimal actual) {
        if (reference == null || reference.signum() <= 0 || actual == null || actual.signum() <= 0
                || !("buy".equalsIgnoreCase(side) || "sell".equalsIgnoreCase(side))) return null;
        var move = "buy".equalsIgnoreCase(side) ? actual.subtract(reference) : reference.subtract(actual);
        return move.movePointRight(4).divide(reference, 6, java.math.RoundingMode.HALF_UP);
    }

    private void write(String owner, String id, String scan, Long agent, String symbol, String side, String stage,
                       String reason, BigDecimal price, Map<String, ?> facts, String submission) {
        write(owner, id, scan, agent, symbol, side, stage, reason, price, facts, submission, null);
    }

    private void write(String owner, String id, String scan, Long agent, String symbol, String side, String stage,
                       String reason, BigDecimal price, Map<String, ?> facts, String submission, String execution) {
        writeAt(Instant.now(), owner, id, scan, agent, symbol, side, stage, reason, price, facts, submission, execution);
    }

    private void writeAt(Instant stamp, String owner, String id, String scan, Long agent, String symbol, String side,
                         String stage, String reason, BigDecimal price, Map<String, ?> facts,
                         String submission, String execution) {
        try {
            // TIMESTAMP(6) must never make a receipt predate its signal.
            if (stamp.getNano() % 1000 != 0) stamp = stamp.plusNanos(1000 - stamp.getNano() % 1000);
            var serialized = mapper.writer()
                    .without(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(facts);
            long dbStart = System.nanoTime();
            int inserted = db.update("""
                    INSERT INTO quant_decision_event
                    (owner_name, venue, decision_id, scan_id, agent_id, inst_id, direction, stage, reason_code,
                     reference_price, rule_version, observed_at, facts, submission_id, execution_key, pending_ref)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, owner, venue, id, scan, agent, symbol, side, stage,
                    reason == null ? null : reason.substring(0, Math.min(120, reason.length())),
                    price, VERSION, Timestamp.from(stamp), serialized, submission, execution,
                    facts.get("pendingId") == null ? null : facts.get("pendingId").toString());
            com.example.quant.latency.ExecutionSpan.stage("database",System.nanoTime()-dbStart);
            if (inserted != 1) throw new IllegalStateException("JOURNAL_RECEIPT_MISSING");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("JOURNAL_DATA_INVALID", e);
        }
    }

    private JsonNode read(String json) {
        try { return mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(json); }
        catch (JsonProcessingException e) { return mapper.createObjectNode().put("status", "INVALID"); }
    }

    private static BigDecimal price(Map<String, ?> facts) {
        Object value = facts.get("price");
        return value == null ? null : new BigDecimal(value.toString());
    }

    public static Map<String, Object> fields(Object... pairs) {
        var values = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) values.put((String) pairs[i], pairs[i + 1]);
        return values;
    }

    private static String owner() {
        return AuthUserContext.currentUsername().orElseThrow(() -> new IllegalStateException("JOURNAL_OWNER_MISSING"));
    }
}

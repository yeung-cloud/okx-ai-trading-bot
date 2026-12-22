package com.example.quant.agent.journal;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Each ledger insert carries its own durable delivery marker. Delivery does not run in order or
 * protection transactions. A crash after publishing but before clearing simply replays the same fill.
 */
@Component
public final class FillJournalRelay implements AutoCloseable {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(FillJournalRelay.class);
    private final JdbcTemplate db;
    private final DecisionJournal journal;
    private final String mode;
    private final boolean enabled;
    private long ordinaryCursor;
    private long fixedCursor;
    private final long[] deliveryCursor = new long[Delivery.values().length];
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                var thread = new Thread(work, "journal-fills");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    public FillJournalRelay(JdbcTemplate db, DecisionJournal journal, TradingProperties trading) {
        this.db = db;
        this.journal = journal;
        this.mode = trading.mode().name();
        this.enabled = trading.mode().writesEnabled();
    }

    @Scheduled(initialDelay = 3000, fixedDelay = 3000)
    void schedule() {
        worker.execute(this::drain);
    }

    private record Row(long id, DecisionJournal.Fill fill) {}

    // An unbound current order can be a future protective child, or an unrelated manual trade.
    // Leave the marker in place until a unique local identity is confirmed. Do not publish a
    // guessed role as the authoritative fill, or let unrelated external orders block analytics.
    private static final String ORDINARY_SCOPE = """
            FROM trade_fill f LEFT JOIN trade_order o ON f.pending_order_id IS NULL
                AND f.user_name=o.user_name AND f.exchange_mode=o.exchange_mode AND f.inst_id=o.inst_id
                AND f.ord_id=o.okx_ord_id AND f.side=o.side AND o.pending_order_id IS NOT NULL AND o.pending_order_id<>''
                AND (f.pos_side IS NULL OR f.pos_side='' OR o.pos_side IS NULL OR o.pos_side='' OR f.pos_side=o.pos_side)
                AND ((o.reduce_only=FALSE AND o.order_role='ENTRY' AND f.cl_ord_id<>'' AND f.cl_ord_id=o.cl_ord_id)
                     OR (o.reduce_only=TRUE AND o.parent_algo_id<>'' AND o.order_role IN
                         ('STOP_LOSS','TAKE_PROFIT','TP1','TP2','TP3','SIDEWAYS_TP')))
                AND NOT EXISTS (SELECT 1 FROM trade_order x WHERE x.id<>o.id AND x.user_name=o.user_name
                    AND x.exchange_mode=o.exchange_mode AND x.inst_id=o.inst_id AND x.okx_ord_id=o.okx_ord_id)
            LEFT JOIN close_position_record c ON f.pending_order_id IS NULL AND o.id IS NULL
                AND c.user_name=f.user_name AND c.exchange_mode=f.exchange_mode AND c.inst_id=f.inst_id
                AND c.close_order_id=f.ord_id AND c.single_symbol_agent_id IS NULL AND c.status='CLOSED'
                AND c.pending_order_id IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM close_position_record x WHERE x.id<>c.id AND x.user_name=c.user_name
                        AND x.exchange_mode=c.exchange_mode AND x.inst_id=c.inst_id AND x.close_order_id=c.close_order_id
                        AND x.status='CLOSED' AND x.pending_order_id IS NOT NULL)
            WHERE f.journal_pending=TRUE AND (f.pending_order_id IS NOT NULL OR o.id IS NOT NULL
                OR c.id IS NOT NULL OR f.journal_role='CLOSE')
            """;
    private static final String ORDINARY = """
            SELECT f.id, f.user_name, f.exchange_mode, f.cl_ord_id, f.inst_id, f.ord_id, f.trade_id,
                   f.side, CASE WHEN c.id IS NOT NULL THEN 'CLOSE' ELSE COALESCE(o.order_role,f.journal_role) END,
                   f.fill_px, f.fill_sz, f.fee, f.fee_ccy, f.exchange_fill_time,
                   COALESCE(o.protection_trigger_price, f.journal_reference),
                   COALESCE(f.pending_order_id,o.pending_order_id,c.pending_order_id),
                   COALESCE(o.user_name,c.user_name),COALESCE(o.inst_id,c.inst_id),COALESCE(o.okx_ord_id,c.close_order_id),
                   o.cl_ord_id, o.order_role
            """ + ORDINARY_SCOPE + " AND f.exchange_mode=? AND f.id>? ORDER BY f.id LIMIT 64";
    private static final String FIXED = """
            SELECT f.id, r.user_name, r.exchange_mode, r.entry_client_id, r.symbol, f.order_id,
                   f.exchange_trade_id, f.side, f.level_code, f.price, f.size, f.signed_fee,
                   f.fee_currency, f.executed_at, f.reference_price, NULL
            FROM single_symbol_execution_fill f JOIN single_symbol_trade_record r ON r.id=f.trade_record_id
            WHERE r.exchange_mode=? AND f.journal_pending=TRUE AND f.id>? ORDER BY f.id LIMIT 64
            """;

    private enum Delivery {
        OPEN("open","single_symbol_trade_record","symbol","COALESCE(entry_client_id,order_id)","journal_open"),
        EXIT("exit","single_symbol_trade_record","symbol","COALESCE(entry_client_id,order_id)","journal_exit"),
        SETTLED("settlement","close_position_record","inst_id","pending_order_id","journal_exit");

        final String type, select, clear;
        Delivery(String type, String table, String symbol, String reference, String receipt) {
            this.type = type;
            select = "SELECT id,user_name," + symbol + "," + reference + "," + receipt + " FROM " + table
                    + " WHERE " + receipt + "_mode=? AND id>? ORDER BY id LIMIT 64";
            clear = "UPDATE " + table + " SET " + receipt + "_mode=NULL," + receipt + "=NULL WHERE id=? AND "
                    + receipt + "_mode=? AND " + receipt + "=?";
        }
    }
    private record Receipt(long id, String owner, String symbol, String reference, String body) {}

    private void deliver(Delivery type) {
        try {
            int index = type.ordinal();
            var batch = db.query(type.select, (rs,n) -> new Receipt(rs.getLong(1),rs.getString(2),rs.getString(3),
                    rs.getString(4),rs.getString(5)),mode,deliveryCursor[index]);
            deliveryCursor[index] = batch.size() < 64 ? 0 : batch.get(batch.size()-1).id();
            for (var r : batch) {
                if (journal.redeliver(r.owner(),r.symbol(),r.reference(),type.type,r.body()))
                    db.update(type.clear,r.id(),mode,r.body());
            }
        } catch (RuntimeException failure) {
            LOG.warn("Position journal pending type={} cause={}",type,failure.getClass().getSimpleName());
        }
    }

    void drain() {
        for (var type : Delivery.values()) deliver(type);
        if (!enabled) return;
        for (boolean fixed : List.of(false, true)) {
            try {
                long cursor = fixed ? fixedCursor : ordinaryCursor;
                var rows = db.query(fixed ? FIXED : ORDINARY, (rs, n) -> {
                    // Recheck the exact identity after the database's collation-based join.
                    if (!fixed && rs.getString(17) != null && (!rs.getString(17).equals(rs.getString(2))
                            || !rs.getString(18).equals(rs.getString(5)) || !rs.getString(19).equals(rs.getString(6))
                            || "ENTRY".equals(rs.getString(21)) && !java.util.Objects.equals(rs.getString(20),rs.getString(4))))
                        return new Row(rs.getLong(1), null);
                    var time = rs.getTimestamp(14);
                    return new Row(rs.getLong(1), new DecisionJournal.Fill(rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                            rs.getString(9), rs.getBigDecimal(10), rs.getBigDecimal(11), rs.getBigDecimal(12),
                            rs.getString(13), time == null ? null : time.toInstant(), rs.getBigDecimal(15), rs.getString(16)));
                }, mode, cursor);
                // Wrap to pick up earlier transactions that committed late. A bad receipt cannot starve others.
                long next = rows.size() < 64 ? 0 : rows.get(rows.size() - 1).id();
                if (fixed) fixedCursor = next;
                else ordinaryCursor = next;
                for (var row : rows) {
                    if (row.fill() != null && journal.publish(row.fill())) {
                        db.update(fixed
                                ? "UPDATE single_symbol_execution_fill SET journal_pending=NULL WHERE id=? AND journal_pending=TRUE"
                                : "UPDATE trade_fill SET journal_pending=NULL WHERE id=? AND journal_pending=TRUE", row.id());
                    }
                }
            } catch (RuntimeException failure) {
                LOG.warn("Fill journal pending fixed={} cause={}", fixed, failure.getClass().getSimpleName());
            }
        }
    }

    public boolean pending() {
        String owner = AuthUserContext.currentUsername().orElseThrow();
        return db.query("SELECT f.user_name " + ORDINARY_SCOPE + """
                AND f.user_name=? AND f.exchange_mode=?
                UNION ALL
                SELECT user_name FROM trade_order WHERE user_name=? AND exchange_mode=? AND fill_facts_pending=TRUE
                UNION ALL
                SELECT r.user_name FROM single_symbol_execution_fill f
                JOIN single_symbol_trade_record r ON r.id=f.trade_record_id
                WHERE r.user_name=? AND r.exchange_mode=? AND f.journal_pending=TRUE
                UNION ALL
                SELECT user_name FROM single_symbol_trade_record WHERE user_name=?
                  AND (journal_open_mode=? OR journal_exit_mode=?)
                UNION ALL
                SELECT user_name FROM close_position_record WHERE user_name=? AND journal_exit_mode=?
                """, (rs,n) -> rs.getString(1), owner,mode,owner,mode,owner,mode,owner,mode,mode,owner,mode)
                .stream().anyMatch(owner::equals);
    }

    @PreDestroy @Override public void close() { worker.shutdown(); }
}

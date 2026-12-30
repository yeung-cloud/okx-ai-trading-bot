package com.example.quant.account;

import com.example.quant.config.TradingMode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Local evidence only. The caller holds the same owner lock as order submission until the new binding commits. */
@Component
public class BindingExposureGuard {
    private final NamedParameterJdbcTemplate db;
    private final OkxCredentialCodec codec;
    private final ObjectMapper json;

    public BindingExposureGuard(JdbcTemplate jdbc, OkxCredentialCodec codec, ObjectMapper json) {
        this.db = new NamedParameterJdbcTemplate(jdbc);
        this.codec = codec;
        this.json = json;
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public void requireSafeChange(String owner, TradingMode mode, String requestedKey) {
        var scope = Map.of("owner", owner, "mode", mode.name());
        if (!exposed(scope) || sameAuthority(owner, requestedKey)) return;
        throw new IllegalStateException("账户仍有持仓、委托或待对账记录，绑定未变更。请恢复原绑定并完成对账后再更换。");
    }

    // UNKNOWN and pre-scope rows belong to the current isolated database and cannot prove a flat account.
    // Compare the returned owner exactly as well: an SQL collation can ignore case or accents.
    private boolean exposed(Map<String, String> scope) {
        String owner = scope.get("owner");
        var owners = db.queryForList("""
                select user_name from pending_order_state
                 where user_name=:owner and (exchange_mode in (:mode,'UNKNOWN') or exchange_mode is null)
                   and ((status not in ('CLOSED','CANCELLED','FAILED','EXPIRED','REJECTED','ENTRY_TIMEOUT_CANCELLED')
                         and (status not in ('PENDING_CONFIRM','CREATED') or expire_at is null
                              or expire_at >= current_timestamp or submitted_at is not null))
                        or (status='REJECTED' and trim(external_order_id)<>''))
                union all
                select user_name from close_position_record
                 where user_name=:owner and (exchange_mode in (:mode,'UNKNOWN') or exchange_mode is null)
                   and status in ('CLOSE_SUBMITTING','CLOSE_SUBMIT_UNKNOWN','CLOSE_SUBMITTED',
                                  'CLOSED_RECONCILING','EMERGENCY_ATTENTION_REQUIRED')
                union all
                select user_name from exchange_position_state
                 where user_name=:owner and (exchange_mode in (:mode,'UNKNOWN') or exchange_mode is null)
                   and ownership<>'CLOSED' and (size_value<>0 or size_value is null)
                union all
                select r.user_name from single_symbol_trade_record r
                 where r.user_name=:owner and (r.exchange_mode in (:mode,'UNKNOWN') or r.exchange_mode is null)
                   and (r.order_id is null or r.order_id not like 'PAPER-%')
                   and (r.status<>'CLOSED' or (trim(r.attached_algo_id)<>'' and r.attachment_terminal=false)
                        or exists (select 1 from single_symbol_protection_leg l where l.trade_id=r.id and l.terminal=false))
                """, scope, String.class);
        return owners.contains(owner) || activeAgent(scope) || unresolvedOrder(scope);
    }

    private boolean activeAgent(Map<String, String> scope) {
        return Boolean.TRUE.equals(db.query("""
                select user_name, pending_entry_json,
                       (coalesce(active_order_id,'') not like 'PAPER-%' and
                        (trim(coalesce(active_position_side,''))<>'' or trim(coalesce(active_order_id,''))<>''
                         or coalesce(active_contract_size,0)<>0)) as holding
                  from quant_trading_agent
                 where user_name=:owner and run_mode<>'PAPER'
                   and (archived_exchange_mode in (:mode,'UNKNOWN') or archived_exchange_mode is null)
                """, scope, rows -> {
            while (rows.next()) {
                if (!scope.get("owner").equals(rows.getString("user_name"))) continue;
                if (rows.getBoolean("holding")) return true;
                String intent = rows.getString("pending_entry_json");
                if (intent == null || intent.isBlank()) continue;
                try {
                    String venue = json.readTree(intent).path("exchangeMode").asText();
                    if (scope.get("mode").equals(venue) || !("LIVE".equals(venue) || "DEMO".equals(venue))) return true;
                } catch (JsonProcessingException unreadable) {
                    return true;
                }
            }
            return false;
        }));
    }

    private record Order(String owner, String symbol, String orderId, String side, String positionSide,
                         boolean reduceOnly, boolean fixedCandidate) {}

    private boolean unresolvedOrder(Map<String, String> scope) {
        var rows = db.query("""
                select user_name, inst_id, okx_ord_id, side, pos_side, reduce_only,
                       (exchange_mode=:mode and status='RECONCILING' and coalesce(fill_facts_pending,false)=false
                        and pending_order_id is null and trade_plan_id is null
                        and (reduce_only=true or order_role='ENTRY')) as fixed_candidate
                  from trade_order
                 where user_name=:owner and (exchange_mode in (:mode,'UNKNOWN') or exchange_mode is null)
                   and (fill_facts_pending=true
                        or status not in ('FILLED','CANCELED','CANCELLED','PARTIALLY_FILLED_CANCELED','REJECTED',
                                          'FAILED','INACTIVE','INVALID','CLOSED','EXPIRED','ALGO_EFFECTIVE')
                        or (status='ALGO_EFFECTIVE' and coalesce(pnl_completeness,'UNKNOWN')<>'COMPLETE'))
                """, scope, (rs, index) -> new Order(rs.getString("user_name"), rs.getString("inst_id"),
                rs.getString("okx_ord_id"), rs.getString("side"), rs.getString("pos_side"),
                rs.getBoolean("reduce_only"), rs.getBoolean("fixed_candidate")));
        return rows.stream().anyMatch(row -> scope.get("owner").equals(row.owner())
                && !settledFixedOrder(row, scope.get("mode")));
    }

    // Old fixed-symbol orders can retain a generic RECONCILING projection after their independent ledger closed.
    // Require a unique exact match, including proof of termination for a protective exit.
    private boolean settledFixedOrder(Order row, String mode) {
        if (!row.fixedCandidate() || row.orderId() == null || row.orderId().isBlank() || row.symbol() == null
                || !("buy".equalsIgnoreCase(row.side()) || "sell".equalsIgnoreCase(row.side()))) return false;
        String direction = "buy".equalsIgnoreCase(row.side()) != row.reduceOnly() ? "LONG" : "SHORT";
        if (row.positionSide() != null && !row.positionSide().isBlank() && !"net".equalsIgnoreCase(row.positionSide())
                && !direction.equalsIgnoreCase(row.positionSide())) return false;
        var matches = db.queryForList("""
                select r.user_name from single_symbol_trade_record r
                 where r.user_name=:owner and r.exchange_mode=:mode and r.symbol=:symbol and r.direction=:direction
                   and r.status='CLOSED' and r.closed_at is not null and r.order_id not like 'PAPER-%'
                   and ((:exit=false and r.order_id=:id)
                        or (:exit=true and ((r.attached_algo_id=:id and r.attachment_terminal=true)
                            or exists (select 1 from single_symbol_protection_leg l
                                        where l.trade_id=r.id and l.exchange_order_id=:id and l.terminal=true))))
                """, Map.of("owner", row.owner(), "mode", mode, "symbol", row.symbol(), "direction", direction,
                "exit", row.reduceOnly(), "id", row.orderId()), String.class);
        return matches.stream().filter(row.owner()::equals).count() == 1;
    }

    private boolean sameAuthority(String owner, String requestedKey) {
        // saveActive appends a fresh identity; deleteActive revokes it in place. Rebinding after unbind
        // can only recover that last identity, never an older row with a matching mask or timestamp.
        Long previous = db.query("""
                select user_name,id,active from quant_okx_credential where user_name=:owner order by active desc,id desc
                """, Map.of("owner",owner), rs -> {
            Long active = null;
            while (rs.next()) {
                if (!owner.equals(rs.getString("user_name"))) continue;
                if (!rs.getBoolean("active")) return active == null ? Long.valueOf(rs.getLong("id")) : active;
                if (active != null) return null;
                active = rs.getLong("id");
            }
            return active;
        });
        if (previous == null) return false;
        String encoded = db.queryForObject("select api_key_encoded from quant_okx_credential where id=:id and user_name=:owner",
                Map.of("id",previous,"owner",owner), String.class);
        try {
            return requestedKey.equals(codec.decode(encoded));
        } catch (RuntimeException invalidCredential) {
            return false;
        }
    }
}

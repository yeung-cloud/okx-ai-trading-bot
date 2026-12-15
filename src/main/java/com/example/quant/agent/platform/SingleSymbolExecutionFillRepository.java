package com.example.quant.agent.platform;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface SingleSymbolExecutionFillRepository extends JpaRepository<SingleSymbolExecutionFill, Long> {
    List<SingleSymbolExecutionFill> findByTradeRecordIdInOrderByExecutedAtAscIdAsc(List<Long> ids);

    interface Due {
        Long getId();
        long getCursorIndex();
    }

    @Query(value = """
            SELECT id, fill_audit_cursor AS cursorIndex FROM single_symbol_trade_record
            WHERE fill_audit_complete = FALSE AND exit_policy_json IS NOT NULL
              AND (fill_audit_after IS NULL OR fill_audit_after <= :now)
            ORDER BY fill_audit_after, id LIMIT 8
            """, nativeQuery = true)
    List<Due> due(Instant now);

    @Modifying @Transactional
    @Query(value = """
            UPDATE single_symbol_trade_record SET fill_audit_after = :lease, fill_audit_cursor = fill_audit_cursor + 1
            WHERE id = :id AND fill_audit_complete = FALSE AND (fill_audit_after IS NULL OR fill_audit_after <= :now)
            """, nativeQuery = true)
    int claim(long id, Instant now, Instant lease);

    @Modifying @Transactional
    @Query(value = """
            UPDATE single_symbol_trade_record SET fill_audit_after = :next, fill_audit_complete = :complete
            WHERE id = :id AND fill_audit_after = :lease
            """, nativeQuery = true)
    int finish(long id, Instant lease, Instant next, boolean complete);
}

package com.example.quant.agent.platform;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TradingAgentRepository extends JpaRepository<TradingAgentEntity, Long> {
    /**
     * A market screen is informational. Change the two display fields only, never the
     * revision, cooldown or trading controls used by an already queued timer. An actual
     * lifecycle, configuration or intent change invalidates this snapshot as usual.
     */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("""
            update TradingAgentEntity a set a.lastDecision=:decision, a.lastSummary=:summary
            where a.id=:id and a.userName=:owner and a.activeSymbol=:symbol and a.revision=:revision
              and a.mode=com.example.quant.agent.platform.TradingAgentMode.SINGLE_SYMBOL
              and a.status=com.example.quant.agent.platform.TradingAgentStatus.RUNNING
              and a.runMode in (com.example.quant.agent.platform.TradingAgentRunMode.AUTO,
                                com.example.quant.agent.platform.TradingAgentRunMode.PAPER)
              and a.archivedAt is null and a.exitOnly=false and a.pendingEntryJson is null
              and (a.activePositionSide is null or trim(a.activePositionSide)='')
            """)
    int displayMarketScreen(Long id, String owner, String symbol, long revision, String decision, String summary);

    // Scalar projection bypasses a potentially stale managed agent in the current persistence context.
    @org.springframework.data.jpa.repository.Query("""
            select a.revision from TradingAgentEntity a
            where a.id=:id and a.userName=:owner and a.status=:status and a.archivedAt is null
              and a.runMode=com.example.quant.agent.platform.TradingAgentRunMode.AUTO
              and a.mode=com.example.quant.agent.platform.TradingAgentMode.MULTI_SYMBOL
            """)
    Optional<Long> executionRevision(Long id, String owner, TradingAgentStatus status);

    @org.springframework.data.jpa.repository.Query("""
            select a.revision from TradingAgentEntity a
            where a.id=:id and a.userName=:owner and a.status=:status and a.archivedAt is null
              and a.runMode=com.example.quant.agent.platform.TradingAgentRunMode.MANUAL_CONFIRM
              and a.mode=com.example.quant.agent.platform.TradingAgentMode.MULTI_SYMBOL
            """)
    Optional<Long> manualExecutionRevision(Long id,String owner,TradingAgentStatus status);

    @org.springframework.data.jpa.repository.Query("""
            select a.revision from TradingAgentEntity a
            where a.id=:id and a.userName=:owner and a.status=com.example.quant.agent.platform.TradingAgentStatus.RUNNING
              and a.archivedAt is null and a.exitOnly=false
              and a.runMode=com.example.quant.agent.platform.TradingAgentRunMode.AUTO
              and a.mode=com.example.quant.agent.platform.TradingAgentMode.SINGLE_SYMBOL
              and a.pendingEntryJson is not null and (a.activePositionSide is null or trim(a.activePositionSide)='')
            """)
    Optional<Long> fixedExecutionRevision(Long id, String owner);

    /** Pre-leverage fence. No entry intent has yet been attached to the agent. */
    @org.springframework.data.jpa.repository.Query("""
            select a.revision from TradingAgentEntity a
            where a.id=:id and a.userName=:owner and a.status=com.example.quant.agent.platform.TradingAgentStatus.RUNNING
              and a.archivedAt is null and a.exitOnly=false and a.activeSymbol=:symbol
              and a.runMode=com.example.quant.agent.platform.TradingAgentRunMode.AUTO
              and a.mode=com.example.quant.agent.platform.TradingAgentMode.SINGLE_SYMBOL
              and a.pendingEntryJson is null and (a.activePositionSide is null or trim(a.activePositionSide)='')
            """)
    Optional<Long> fixedApprovalRevision(Long id, String owner, String symbol);

    // Serialize memory mutations even when the agent has no memory rows yet.
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from TradingAgentEntity a where a.id = :id and a.userName = :owner")
    Optional<TradingAgentEntity> lockMemoryOwner(Long id, String owner);

    /** merge() returns the managed copy. The detached caller needs its post-flush revision. */
    default long flushRevision(TradingAgentEntity agent) {
        return saveAndFlush(agent).getRevision();
    }

    @org.springframework.data.jpa.repository.Query("select a from TradingAgentEntity a where a.userName = :userName and a.archivedAt is null order by a.updatedAt desc")
    List<TradingAgentEntity> findByUserNameOrderByUpdatedAtDesc(String userName);

    @org.springframework.data.jpa.repository.Query("select a from TradingAgentEntity a where a.id = :id and a.userName = :userName and a.archivedAt is null")
    Optional<TradingAgentEntity> findByIdAndUserName(Long id, String userName);

    List<TradingAgentEntity> findByStatusOrderByUpdatedAtAsc(TradingAgentStatus status);

    List<TradingAgentEntity> findByModeAndActiveSymbolIsNotNull(TradingAgentMode mode);

    Optional<TradingAgentEntity> findByUserNameAndActiveSymbol(String userName, String activeSymbol);

    long countByUserNameAndModeAndActiveSymbolIsNotNull(String userName, TradingAgentMode mode);

    List<TradingAgentEntity> findByArchivedAtIsNotNullAndActivePositionSideIsNotNull();

    List<TradingAgentEntity> findByArchivedAtIsNull();

    @org.springframework.data.jpa.repository.Query("select count(a) from TradingAgentEntity a where a.userName = :userName and a.archivedAt is null")
    long countByUserName(String userName);
}

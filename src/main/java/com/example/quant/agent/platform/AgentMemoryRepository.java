package com.example.quant.agent.platform;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentMemoryRepository extends JpaRepository<AgentMemoryEntity, Long> {
    boolean existsByAgentIdAndSourceTradeId(Long agentId, Long sourceTradeId);
    long countByAgentId(Long agentId);
    Optional<AgentMemoryEntity> findFirstByAgentIdAndPinnedFalseOrderByCreatedAtAscIdAsc(Long agentId);

    List<AgentMemoryEntity> findByAgentIdAndUserNameOrderByPinnedDescUpdatedAtDesc(Long agentId, String userName);

    List<AgentMemoryEntity> findByAgentIdAndUserNameAndEnabledTrueOrderByPinnedDescUpdatedAtDescIdDesc(Long agentId, String userName);

    @org.springframework.data.jpa.repository.Query("""
            select m from AgentMemoryEntity m
            where m.agentId = :agentId and m.userName = :owner and m.enabled = true
              and m.createdAt < :asOf and m.updatedAt < :asOf
              and (m.sourceTradeId is null or exists (
                  select t.id from SingleSymbolTradeRecordEntity t
                  where t.id = m.sourceTradeId and t.agentId = m.agentId and t.userName = m.userName
                    and t.status = 'CLOSED' and t.closedAt < :asOf and t.settlementReceivedAt < :asOf))
            order by m.pinned desc, m.updatedAt desc, m.id desc
            """)
    List<AgentMemoryEntity> visibleForReview(Long agentId, String owner, java.time.Instant asOf);

    Optional<AgentMemoryEntity> findByIdAndAgentIdAndUserName(Long id, Long agentId, String userName);
}

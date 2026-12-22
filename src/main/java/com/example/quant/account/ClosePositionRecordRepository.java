package com.example.quant.account;

import java.util.List;
import java.util.Optional;
import java.time.Instant;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ClosePositionRecordRepository extends JpaRepository<ClosePositionRecordEntity, Long> {
    List<ClosePositionRecordEntity> findByUserNameOrderByCreatedAtDesc(String userName, Pageable pageable);

    List<ClosePositionRecordEntity> findByUserNameAndInstIdAndStatusAndCreatedAtGreaterThanEqual(
            String userName, String instId, String status, Instant createdAt);

    @Query("select distinct r.userName from ClosePositionRecordEntity r where r.status in :statuses")
    List<String> findOwnersWithStatusIn(@Param("statuses") List<String> statuses);

    long countByUserName(String userName);

    List<ClosePositionRecordEntity> findByStatus(String status);

    List<ClosePositionRecordEntity> findByUserNameAndStatus(String userName, String status);

    List<ClosePositionRecordEntity> findByUserNameAndPendingOrderIdOrderByCreatedAtDesc(String userName,
                                                                                        String pendingOrderId);

    Optional<ClosePositionRecordEntity> findByUserNameAndCloseClOrdIdAndExchangeMode(String userName, String closeClOrdId, String exchangeMode);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update ClosePositionRecordEntity record
               set record.status = 'CLOSE_SUBMITTING',
                   record.requestSent = false,
                   record.errorMessage = null,
                   record.errorClass = null,
                   record.recoveryResult = 'RETRY_CLAIMED',
                   record.updatedAt = :updatedAt
             where record.id = :id
               and record.source in ('MAX_HOLD_TIMEOUT', 'SHORT_TERM_EXIT')
               and record.status = 'CLOSE_FAILED_BEFORE_SEND'
               and record.requestSent = false and record.closeOrderId is null
               and record.errorClass = 'LOCAL_VALIDATION'
               and record.recoveryResult = 'TIMED_NOT_SENT_CONFIRMED'
            """)
    int claimRetry(@Param("id") Long id, @Param("updatedAt") Instant updatedAt);

    // A stale reader may see the same status again after another retry failed before submission.
    // Compare the attempt number and advance it in the same transaction as the exclusive claim.
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update ClosePositionRecordEntity record
               set record.status = 'CLOSE_SUBMITTING',
                   record.errorClass = null,
                   record.recoveryResult = 'SAFETY_RETRY_CLAIMED',
                   record.retryCount = record.retryCount + 1,
                   record.lastAttemptAt = :now, record.nextAttemptAt = null,
                   record.updatedAt = :now
             where record.id = :id and record.source = 'SAFETY'
               and record.status = 'CLOSE_FAILED_BEFORE_SEND'
               and record.requestSent = false and record.closeOrderId is null
               and record.errorClass = 'LOCAL_VALIDATION'
               and record.recoveryResult = 'SAFETY_NOT_SENT_CONFIRMED'
               and record.retryCount = :attempts and record.retryCount < :maxAttempts
               and record.nextAttemptAt <= :now
            """)
    int claimSafetyRetry(@Param("id") Long id, @Param("attempts") int attempts,
                         @Param("maxAttempts") int maxAttempts, @Param("now") Instant now);

    @Query("""
            select distinct r.userName from ClosePositionRecordEntity r
            where r.exchangeMode = :mode and r.status = 'CLOSED' and r.singleSymbolAgentId is null
              and r.pendingOrderId is not null and r.fundingFee is null and r.updatedAt >= :since
              and (r.nextAttemptAt is null or r.nextAttemptAt <= :now)
            """)
    List<String> fundingDueOwners(String mode, Instant since, Instant now);

    List<ClosePositionRecordEntity> findByUserNameAndExchangeModeOrderByCreatedAtDesc(
            String userName, String exchangeMode, Pageable pageable);
    long countByUserNameAndExchangeMode(String userName, String exchangeMode);
}

package com.example.quant.order;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PendingOrderRepository extends JpaRepository<PendingOrderEntity, String> {
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @org.springframework.data.jpa.repository.Query("""
            select p from PendingOrderEntity p where p.userName=:owner and p.exchangeMode=:mode and
              (p.status not in ('CANCELLED','EXPIRED','REJECTED','FAILED','ENTRY_TIMEOUT_CANCELLED','CLOSED')
                or (p.status='ENTRY_TIMEOUT_CANCELLED' and p.submittedAt is not null)
                or (p.status='REJECTED' and p.externalOrderId is not null and p.externalOrderId <> ''))
            """)
    List<PendingOrderEntity> recoveryScope(String owner, String mode);

    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @org.springframework.data.jpa.repository.Query("""
            select p from PendingOrderEntity p where p.userName=:owner and p.exchangeMode=:mode and p.id in :ids
            """)
    List<PendingOrderEntity> persistedForOwner(String owner, String mode, Collection<String> ids);

    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @org.springframework.data.jpa.repository.Query("""
            select p.userName,p.exchangeMode,p.id,p.instId from PendingOrderEntity p
             where p.userName=:owner and p.exchangeMode=:mode and p.status in :states
            """)
    List<Object[]> symbolsForAdmission(String owner,String mode,Collection<String> states);

    long countByUserNameAndExchangeModeAndStatusIn(String userName, String mode, Collection<String> statuses);
    List<PendingOrderEntity> findByStatusIn(Collection<String> statuses);
    List<PendingOrderEntity> findByUserNameAndStatusIn(String userName, Collection<String> statuses);

    List<PendingOrderEntity> findByUserNameAndExchangeModeInAndStatusNotIn(
            String userName, Collection<String> modes, Collection<String> excluded);
}

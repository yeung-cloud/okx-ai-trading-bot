package com.example.quant.system;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SystemControlRepository extends JpaRepository<SystemControlEntity, String> {
    // A new transaction and a scalar projection avoid the outer evaluation's repeatable-read snapshot.
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @org.springframework.data.jpa.repository.Query("""
            select s.stateVersion from SystemControlEntity s where s.id='GLOBAL'
              and s.autoTradeOwnerUsername=:owner and s.autoTradeEnabled=true
              and s.emergencyStop=false and s.autoTradeRiskMode='STRICT'
            """)
    java.util.Optional<Long> automaticEntryVersion(String owner);
}

package com.example.quant.risk;

import java.time.LocalDate;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DailyRiskEntryClaimRepository extends JpaRepository<DailyRiskEntryClaimEntity, Long> {
    Optional<DailyRiskEntryClaimEntity> findByUserNameAndTradeDayAndEntryKeyAndExchangeMode(
            String userName, LocalDate tradeDay, String entryKey, String exchangeMode);

    java.util.List<DailyRiskEntryClaimEntity> findByUserNameAndExchangeModeInAndOutcomeRecordedFalse(
            String userName, java.util.Collection<String> modes);

    boolean existsByUserNameAndEntryKeyAndOutcomeRecordedFalseAndExchangeMode(String userName, String entryKey, String exchangeMode);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<DailyRiskEntryClaimEntity> findFirstByUserNameAndEntryKeyAndExchangeMode(String userName, String entryKey, String exchangeMode);
}

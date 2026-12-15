package com.example.quant.ledger;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountBillRepository extends JpaRepository<AccountBillEntity, Long> {
    Optional<AccountBillEntity> findByUserNameAndBillIdAndExchangeMode(String userName, String billId, String exchangeMode);
    List<AccountBillEntity> findByUserNameAndExchangeMode(String userName, String exchangeMode);

    boolean existsByUserNameAndExchangeModeAndCategoryInAndBillTimeGreaterThanEqual(
            String userName, String mode, java.util.Collection<String> categories, java.time.Instant start);
}

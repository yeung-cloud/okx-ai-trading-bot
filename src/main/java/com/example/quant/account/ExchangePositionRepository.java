package com.example.quant.account;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ExchangePositionRepository extends JpaRepository<ExchangePositionEntity, Long> {
    Optional<ExchangePositionEntity> findByUserNameAndInstIdAndPosSideAndExchangeMode(
            String userName, String instId, String posSide, String exchangeMode);
    List<ExchangePositionEntity> findByUserName(String userName);
    List<ExchangePositionEntity> findByOwnershipNot(String ownership);
    long countByUserNameAndOwnershipAndExchangeMode(String userName, String ownership, String exchangeMode);
}

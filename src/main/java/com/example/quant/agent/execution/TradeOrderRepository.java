package com.example.quant.agent.execution;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TradeOrderRepository extends JpaRepository<TradeOrderEntity, Long> {
    boolean existsByReduceOnlyFalseAndStatusIn(Collection<String> statuses);

    Optional<TradeOrderEntity> findFirstByOkxOrdId(String okxOrdId);

    Optional<TradeOrderEntity> findFirstByUserNameAndOkxOrdIdAndExchangeMode(String userName, String okxOrdId, String exchangeMode);

    Optional<TradeOrderEntity> findFirstByClOrdId(String clOrdId);

    Optional<TradeOrderEntity> findFirstByUserNameAndClOrdIdAndExchangeMode(String userName, String clOrdId, String exchangeMode);

    List<TradeOrderEntity> findByStatus(String status);
    List<TradeOrderEntity> findByUserNameAndExchangeModeAndFillFactsPendingTrue(String owner, String mode);

    long countByUserNameAndStatusInAndExchangeMode(String userName, Collection<String> statuses, String exchangeMode);

    List<TradeOrderEntity> findByPendingOrderIdOrderByCreatedAtAsc(String pendingOrderId);

    List<TradeOrderEntity> findByUserNameAndPendingOrderIdOrderByCreatedAtAsc(String userName, String pendingOrderId);

    List<TradeOrderEntity> findByPendingOrderIdAndReduceOnlyTrueAndStatusIn(String pendingOrderId,
                                                                            Collection<String> statuses);

    List<TradeOrderEntity> findByInstIdAndReduceOnlyTrueAndStatusIn(String instId,
                                                                    Collection<String> statuses);

}

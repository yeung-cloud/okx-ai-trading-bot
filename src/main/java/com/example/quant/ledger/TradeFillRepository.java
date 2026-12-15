package com.example.quant.ledger;

import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TradeFillRepository extends JpaRepository<TradeFillEntity, Long> {
    Optional<TradeFillEntity> findByUserNameAndInstIdAndTradeIdAndExchangeMode(
            String userName, String instId, String tradeId, String exchangeMode);
    List<TradeFillEntity> findByUserNameAndExchangeMode(String userName, String exchangeMode);

    @org.springframework.data.jpa.repository.Query("""
            select f from TradeFillEntity f where f.userName = :owner and f.exchangeMode = :mode and exists (
                select r.id from ClosePositionRecordEntity r
                 where r.userName = :owner and r.exchangeMode = :mode and r.status = 'CLOSED' and r.singleSymbolAgentId is null
                   and r.pendingOrderId is not null and r.instId = f.instId
                   and (r.pendingOrderId = f.pendingOrderId
                        or (f.pendingOrderId is null and r.closeOrderId = f.ordId)))
            """)
    List<TradeFillEntity> findSettledLifecycleFills(String owner, String mode);

    @org.springframework.data.jpa.repository.Query("""
            select f from TradeFillEntity f where f.userName = :userName and
              (f.pendingOrderId = :pendingOrderId or (f.pendingOrderId is null and exists (
                  select r.id from ClosePositionRecordEntity r where r.userName = :userName
                    and r.exchangeMode = f.exchangeMode and r.instId = f.instId and r.closeOrderId = f.ordId
                    and r.pendingOrderId = :pendingOrderId and r.singleSymbolAgentId is null and r.status = 'CLOSED'
                    and not exists (select x.id from ClosePositionRecordEntity x where x.userName = r.userName
                      and x.exchangeMode = r.exchangeMode and x.instId = r.instId and x.closeOrderId = r.closeOrderId
                      and x.status = 'CLOSED' and x.pendingOrderId <> r.pendingOrderId))))
            """)
    List<TradeFillEntity> findByUserNameAndPendingOrderId(String userName, String pendingOrderId);
    List<TradeFillEntity> findByPendingOrderId(String pendingOrderId);

    boolean existsByUserNameAndExchangeModeAndFillTimeGreaterThanEqual(
            String userName, String mode, java.time.Instant start);
}

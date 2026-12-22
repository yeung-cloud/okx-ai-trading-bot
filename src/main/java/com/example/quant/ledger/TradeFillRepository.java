package com.example.quant.ledger;

import com.example.quant.agent.execution.TradeOrderEntity;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface TradeFillRepository extends JpaRepository<TradeFillEntity, Long> {
    // V90 did not guess execution time for legacy receipts. Only enrich a missing value
    // after the entire authoritative set has matched. Never change fees, raw time or publication state.
    @org.springframework.data.jpa.repository.Modifying
    @Query(value = """
            UPDATE trade_fill SET exchange_fill_time = :executed
            WHERE id = :id AND user_name = :owner AND exchange_mode = :mode
              AND inst_id = :symbol AND ord_id = :orderId AND trade_id = :tradeId
              AND exchange_fill_time IS NULL
            """, nativeQuery = true)
    int restoreExecutionTime(Long id, String owner, String mode, String symbol, String orderId,
                             String tradeId, java.time.Instant executed);

    Optional<TradeFillEntity> findByUserNameAndInstIdAndTradeIdAndExchangeMode(
            String userName, String instId, String tradeId, String exchangeMode);
    List<TradeFillEntity> findByUserNameAndExchangeMode(String userName, String exchangeMode);
    List<TradeFillEntity> findByUserNameAndExchangeModeAndInstIdAndOrdId(
            String userName, String exchangeMode, String instId, String ordId);

    @Query("select count(o) > 0 from TradeOrderEntity o where o.userName=:owner "
            + "and o.exchangeMode=:mode and o.fillFactsPending=true")
    boolean hasUnverifiedFills(String owner, String mode);

    // A fill can arrive before its order is adopted. Only one verified order may supply a late
    // binding. A triggered algo's child is identified by its exchange id, not the parent's clOrdId.
    String LINK = """
            f.pendingOrderId is null and o.pendingOrderId is not null and o.pendingOrderId <> ''
            and o.userName = f.userName and o.exchangeMode = f.exchangeMode
            and o.instId = f.instId and o.okxOrdId = f.ordId and f.ordId <> '' and f.side = o.side
            and (f.posSide is null or f.posSide = '' or o.posSide is null or o.posSide = '' or f.posSide = o.posSide)
            and ((o.reduceOnly = false and o.orderRole = 'ENTRY' and f.clOrdId <> '' and o.clOrdId = f.clOrdId)
                or (o.reduceOnly = true and o.parentAlgoId is not null and o.parentAlgoId <> ''
                    and o.orderRole in ('STOP_LOSS','TAKE_PROFIT','TP1','TP2','TP3','SIDEWAYS_TP')))
            and not exists (select x.id from TradeOrderEntity x where x.id <> o.id
                and x.userName = o.userName and x.exchangeMode = o.exchangeMode
                and x.instId = o.instId and x.okxOrdId = o.okxOrdId)
            """;

    @Query("select o from TradeOrderEntity o where o.userName=:owner and o.exchangeMode=:mode "
            + "and exists (select f.id from TradeFillEntity f where " + LINK + ")")
    List<TradeOrderEntity> lateBindings(String owner, String mode);

    @Query("""
            select f from TradeFillEntity f where f.userName = :owner and f.exchangeMode = :mode and exists (
                select r.id from ClosePositionRecordEntity r
                 where r.userName = :owner and r.exchangeMode = :mode and r.status = 'CLOSED' and r.singleSymbolAgentId is null
                   and r.pendingOrderId is not null and r.instId = f.instId
                   and (r.pendingOrderId = f.pendingOrderId
                        or (f.pendingOrderId is null and r.closeOrderId = f.ordId)
                        or exists (select o.id from TradeOrderEntity o where o.pendingOrderId = r.pendingOrderId and
            """ + LINK + ")))")
    List<TradeFillEntity> findSettledLifecycleFills(String owner, String mode);

    String BY_PENDING = """
            (f.pendingOrderId = :pendingOrderId
               or exists (select o.id from TradeOrderEntity o where o.pendingOrderId = :pendingOrderId and
            """ + LINK + """
               )
               or (f.pendingOrderId is null and exists (
                  select r.id from ClosePositionRecordEntity r where r.userName = f.userName
                    and r.exchangeMode = f.exchangeMode and r.instId = f.instId and r.closeOrderId = f.ordId
                    and r.pendingOrderId = :pendingOrderId and r.singleSymbolAgentId is null and r.status = 'CLOSED'
                    and not exists (select x.id from ClosePositionRecordEntity x where x.userName = r.userName
                      and x.exchangeMode = r.exchangeMode and x.instId = r.instId and x.closeOrderId = r.closeOrderId
                      and x.status = 'CLOSED' and x.pendingOrderId <> r.pendingOrderId))))
            """;
    @Query("select f from TradeFillEntity f where f.userName = :userName and " + BY_PENDING)
    List<TradeFillEntity> findByUserNameAndPendingOrderId(String userName, String pendingOrderId);
    @Query("select f from TradeFillEntity f where " + BY_PENDING)
    List<TradeFillEntity> findByPendingOrderId(String pendingOrderId);

    boolean existsByUserNameAndExchangeModeAndFillTimeGreaterThanEqual(
            String userName, String mode, java.time.Instant start);
}

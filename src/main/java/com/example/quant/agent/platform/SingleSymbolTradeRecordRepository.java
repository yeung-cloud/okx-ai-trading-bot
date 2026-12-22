package com.example.quant.agent.platform;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SingleSymbolTradeRecordRepository extends JpaRepository<SingleSymbolTradeRecordEntity, Long> {
    @org.springframework.data.jpa.repository.Query("""
            select count(t) from SingleSymbolTradeRecordEntity t
            where t.userName = :owner and t.exchangeMode = :mode and t.status = 'OPEN'
              and (t.orderId is null or t.orderId not like 'PAPER-%')
            """)
    long countOpenPositions(String owner, String mode);

    @org.springframework.data.jpa.repository.Query("""
            select t.id from SingleSymbolTradeRecordEntity t
            where t.userName = :owner and t.exchangeMode = :mode and t.status = 'OPEN'
              and (t.orderId is null or t.orderId not like 'PAPER-%')
            """)
    List<Long> openPositionIds(String owner, String mode);

    @org.springframework.data.jpa.repository.Query("""
            select count(t) from SingleSymbolTradeRecordEntity t
            where t.userName = :owner and t.exchangeMode = :mode and t.status = 'OPEN'
              and (t.orderId is null or t.orderId not like 'PAPER-%')
              and (t.protectionStatus is null or t.protectionStatus not in
                   ('PROTECTION_CONFIRMED','SMALL_POSITION_TRAILING','RUNNER_PROTECTED','SINGLE_TARGET_PROTECTED'))
            """)
    long countProtectionUnverified(String owner, String mode);

    @org.springframework.data.jpa.repository.Query(value = """
            SELECT COUNT(*) FROM single_symbol_protection_leg l
            JOIN single_symbol_trade_record r ON r.id = l.trade_id
            WHERE l.client_id = :clientId AND r.user_name = :owner AND r.symbol = :symbol AND r.exchange_mode = :mode
              AND (LOWER(r.direction) = LOWER(:side) OR :side = 'net')
              AND ((r.direction = 'LONG' AND :orderSide = 'sell') OR (r.direction = 'SHORT' AND :orderSide = 'buy'))
            """, nativeQuery = true)
    long countOwnedProtection(String clientId, String owner, String symbol, String side, String orderSide, String mode);

    @org.springframework.data.jpa.repository.Query(value = """
            SELECT COUNT(*) FROM single_symbol_trade_record r
            WHERE r.user_name = :owner AND r.symbol = :symbol AND r.direction = :direction
              AND r.status = 'CLOSED' AND r.closed_at IS NOT NULL AND r.order_id NOT LIKE 'PAPER-%'
              AND r.exchange_mode = :exchangeMode
              AND ((:reduceOnly = FALSE AND r.order_id = :exchangeId)
                OR (:reduceOnly = TRUE AND ((r.attachment_terminal = TRUE AND r.attached_algo_id = :exchangeId)
                  OR EXISTS (SELECT 1 FROM single_symbol_protection_leg l WHERE l.trade_id = r.id
                              AND l.terminal = TRUE AND l.exchange_order_id = :exchangeId))))
            """, nativeQuery = true)
    long countClosedTradesOwningOrder(String owner, String symbol, String direction, String exchangeMode,
                                      boolean reduceOnly, String exchangeId);

    @org.springframework.data.jpa.repository.Query("""
            select t from SingleSymbolTradeRecordEntity t
            where t.agentId = :agentId and t.userName = :owner and t.symbol = :symbol and t.status = 'CLOSED'
              and ((:mode = 'PAPER' and t.orderId like 'PAPER-%')
                or (:mode in ('LIVE','DEMO') and t.exchangeMode = :mode and t.orderId not like 'PAPER-%'))
              and (t.closedAt < :closedAt or (t.closedAt = :closedAt and t.id <= :tradeId))
            order by t.closedAt desc, t.id desc
            """)
    List<SingleSymbolTradeRecordEntity> recentClosedForReflection(Long agentId, String owner, String symbol, String mode,
            java.time.Instant closedAt, Long tradeId, Pageable pageable);

    interface SettledTrade {
        String getOrderId();
        String getSymbol();
        java.time.Instant getClosedAt();
        java.math.BigDecimal getRealizedPnlUsdt();
    }

    @org.springframework.data.jpa.repository.Query("""
            select r.orderId as orderId, r.symbol as symbol, r.closedAt as closedAt,
                   r.realizedPnlUsdt as realizedPnlUsdt from SingleSymbolTradeRecordEntity r
             where r.userName = :owner and r.exchangeMode = :mode and r.status = 'CLOSED' and r.orderId is not null
               and r.orderId not like 'PAPER-%' and r.closedAt is not null and r.realizedPnlUsdt is not null
             order by r.closedAt, r.id
            """)
    List<SettledTrade> findSettledExchangeTrades(String owner, String mode);

    @org.springframework.data.jpa.repository.Query("""
            select r from SingleSymbolTradeRecordEntity r
             where r.userName = :owner and r.agentId = :agentId and r.status = 'CLOSED'
               and r.closedAt >= :start and r.orderId not like 'PAPER-%'
               and r.exchangeMode = :mode
            """)
    List<SingleSymbolTradeRecordEntity> closedForDailyRisk(String owner, Long agentId, String mode,
                                                           java.time.Instant start);

    List<SingleSymbolTradeRecordEntity> findByAgentIdAndUserNameOrderByOpenedAtDesc(
            Long agentId, String userName, Pageable pageable);

    List<SingleSymbolTradeRecordEntity> findByUserNameOrderByOpenedAtDesc(String userName, Pageable pageable);

    long countByAgentIdAndStatus(Long agentId, String status);

    Optional<SingleSymbolTradeRecordEntity> findFirstByAgentIdAndStatusOrderByOpenedAtDesc(Long agentId, String status);

    Optional<SingleSymbolTradeRecordEntity> findFirstByAgentIdOrderByOpenedAtDesc(Long agentId);

    List<SingleSymbolTradeRecordEntity> findByAgentIdOrderByOpenedAtAsc(Long agentId);

    List<SingleSymbolTradeRecordEntity> findTop6ByAgentIdAndStatusOrderByClosedAtDesc(Long agentId, String status);

    @org.springframework.data.jpa.repository.Query("""
            select t from SingleSymbolTradeRecordEntity t
            where t.agentId = :agentId and t.status = 'CLOSED'
              and t.closedAt < :asOf and t.settlementReceivedAt < :asOf
              and (:direction is null or t.direction = :direction)
              and (:since is null or t.closedAt >= :since)
            order by t.closedAt desc, t.id desc
            """)
    List<SingleSymbolTradeRecordEntity> visibleSettlements(Long agentId, String direction, java.time.Instant since,
                                                         java.time.Instant asOf, Pageable pageable);

    /** Scope before pagination. Late settlements and a previous run mode cannot displace visible outcomes. */
    @org.springframework.data.jpa.repository.Query("""
            select t from SingleSymbolTradeRecordEntity t
            where t.agentId = :agentId and t.userName = :owner and t.status = 'CLOSED'
              and ((:venue = 'PAPER' and t.orderId like 'PAPER-%')
                or (:venue in ('LIVE','DEMO') and t.exchangeMode = :venue and t.orderId not like 'PAPER-%'))
              and t.closedAt < :asOf and t.settlementReceivedAt < :asOf
              and (:direction is null or t.direction = :direction)
              and (:since is null or t.closedAt >= :since)
            order by t.closedAt desc, t.id desc
            """)
    List<SingleSymbolTradeRecordEntity> strategySettlements(
            Long agentId, String owner, String venue, String direction,
            java.time.Instant since, java.time.Instant asOf, Pageable pageable);

    @org.springframework.data.jpa.repository.Query("""
            select r from SingleSymbolTradeRecordEntity r where r.userName = :owner
              and (r.exchangeMode = :mode or r.exchangeMode is null or r.exchangeMode = 'UNKNOWN')
              and (r.orderId is null or r.orderId not like 'PAPER-%')
              and (r.status = 'OPEN' or (r.status = 'CLOSED' and (r.closedAt >= :start or r.closedAt is null)))
            """)
    List<SingleSymbolTradeRecordEntity> riskTrades(String owner, String mode, java.time.Instant start);

    @org.springframework.data.jpa.repository.Query("""
            select coalesce(sum(r.realizedPnlUsdt), 0) from SingleSymbolTradeRecordEntity r
            where r.userName = :owner and r.agentId = :agentId
              and r.status = 'CLOSED' and r.closedAt is not null
              and ((:mode = 'PAPER' and r.orderId like 'PAPER-%')
                or (:mode in ('LIVE','DEMO') and r.exchangeMode = :mode and r.orderId not like 'PAPER-%'))
            """)
    java.math.BigDecimal settledAgentNet(String owner, Long agentId, String mode);
}

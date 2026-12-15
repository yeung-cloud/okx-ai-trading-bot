package com.example.quant.agent.platform;

import com.example.quant.account.ClosePositionRecordEntity;
import com.example.quant.account.ClosePositionRecordRepository;
import com.example.quant.agent.execution.SettledProfitService;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.common.TradingDayResolver;
import com.example.quant.ledger.AccountBillEntity;
import com.example.quant.ledger.AccountBillRepository;
import com.example.quant.ledger.TradeFillEntity;
import com.example.quant.ledger.TradeFillRepository;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.order.PendingOrderEntity;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.risk.DailyRiskEntryClaimRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static java.math.BigDecimal.ZERO;

/** One exchange, account and Shanghai day. Rebuild from durable facts, including after a restart. */
@Service
public class AccountDayRisk {
    private final TradeFillRepository fills;
    private final AccountBillRepository bills;
    private final ClosePositionRecordRepository closes;
    private final SingleSymbolTradeRecordRepository fixed;
    private final DailyRiskEntryClaimRepository claims;
    private final PendingOrderRepository orders;
    private final SingleSymbolExecutionFillRepository executions;
    private final OkxInstrumentRulesProvider instruments;
    private final TradeOrderRepository exchangeOrders;

    public AccountDayRisk(TradeFillRepository fills, AccountBillRepository bills, ClosePositionRecordRepository closes,
            SingleSymbolTradeRecordRepository fixed, DailyRiskEntryClaimRepository claims, PendingOrderRepository orders,
            SingleSymbolExecutionFillRepository executions, OkxInstrumentRulesProvider instruments,
            TradeOrderRepository exchangeOrders) {
        this.fills = fills;
        this.bills = bills;
        this.closes = closes;
        this.fixed = fixed;
        this.claims = claims;
        this.orders = orders;
        this.executions = executions;
        this.instruments = instruments;
        this.exchangeOrders = exchangeOrders;
    }

    public record Snapshot(BigDecimal realized, Map<String, BigDecimal> reservations) {
        public BigDecimal reserved() {
            return reservations.values().stream().reduce(ZERO, BigDecimal::add);
        }

        BigDecimal lossWithPositions(Map<String, BigDecimal> floatingLoss) {
            // Stop loss already measures drawdown from entry. Do not charge the same move twice.
            var losses = new HashMap<>(reservations);
            floatingLoss.forEach((symbol, loss) -> losses.merge(symbol, loss, BigDecimal::max));
            return realized.min(ZERO).abs().add(losses.values().stream().reduce(ZERO, BigDecimal::add));
        }
    }

    private record Key(String symbol, String id) {}
    private record Window(String symbol, Instant first, Instant last) {
        boolean covers(AccountBillEntity bill) {
            return symbol.equals(bill.getInstId()) && !bill.getBillTime().isBefore(first)
                    && !bill.getBillTime().isAfter(last);
        }
    }

    @Transactional(readOnly = true, noRollbackFor = Incomplete.class)
    public Snapshot read(String owner, String mode, LocalDate day, String currentEntry) {
        Instant start = day.atStartOfDay(TradingDayResolver.BUSINESS_ZONE).toInstant();
        Instant end = day.plusDays(1).atStartOfDay(TradingDayResolver.BUSINESS_ZONE).toInstant();
        if (fills.existsByUserNameAndExchangeModeAndFillTimeGreaterThanEqual(owner, "UNKNOWN", start)
                || bills.existsByUserNameAndExchangeModeAndCategoryInAndBillTimeGreaterThanEqual(
                        owner, "UNKNOWN", List.of("TRADE", "FUNDING"), start)) throw unknown();
        var book = new Book(start, end);
        var trades = fixed.riskTrades(owner, mode, start);
        var ids = trades.stream().map(SingleSymbolTradeRecordEntity::getId).toList();
        var details = ids.isEmpty() ? Map.<Long, List<SingleSymbolExecutionFill>>of()
                : executions.findByTradeRecordIdInOrderByExecutedAtAscIdAsc(ids).stream()
                        .collect(Collectors.groupingBy(SingleSymbolExecutionFill::getTradeRecordId));
        for (var trade : trades) {
            if (!mode.equals(trade.getExchangeMode())) throw unknown();
            book.fixedTrade(trade, details.getOrDefault(trade.getId(), List.of()));
        }
        book.ordinary(mode, closes.findByUserNameAndStatus(owner, "CLOSED"),
                fills.findByUserNameAndExchangeMode(owner, mode));
        book.reservations(owner, mode, currentEntry);
        book.funding(bills.findByUserNameAndExchangeMode(owner, mode));
        return new Snapshot(book.net, Map.copyOf(book.reserved));
    }

    private final class Book {
        final Instant start;
        final Instant end;
        final Map<String, BigDecimal> reserved = new HashMap<>();
        final Set<Key> fixedOrders = new HashSet<>();
        final Set<Key> seenFills = new HashSet<>();
        final Set<String> managed = new HashSet<>();
        final Set<String> settled = new HashSet<>();
        final Map<Window, BigDecimal> overnightFunding = new HashMap<>();
        final List<Window> includedFunding = new ArrayList<>();
        final Map<String, List<TradeFillEntity>> lifecycle = new HashMap<>();
        BigDecimal net = ZERO;

        Book(Instant start, Instant end) {
            this.start = start;
            this.end = end;
        }

        boolean today(Instant time) {
            return time != null && !time.isBefore(start) && time.isBefore(end);
        }

        void fixedTrade(SingleSymbolTradeRecordEntity trade, List<SingleSymbolExecutionFill> facts) {
            String symbol = trade.getSymbol();
            if (trade.getOrderId() == null || trade.getOpenedAt() == null) throw unsettled();
            if (!fixedOrders.add(new Key(symbol, trade.getOrderId()))) return;
            managed.add(symbol);
            boolean closed = "CLOSED".equals(trade.getStatus());
            if (closed && (!today(trade.getClosedAt()) || trade.getRealizedPnlUsdt() == null)) throw unsettled();
            boolean wholeDay = closed && today(trade.getOpenedAt());
            BigDecimal exited = ZERO;
            for (var fill : facts) {
                fixedOrders.add(new Key(symbol, fill.getOrderId()));
                if (!seenFills.add(new Key(symbol, fill.getExchangeTradeId()))) continue;
                boolean entry = "ENTRY".equals(fill.getLevel());
                if (!entry) exited = exited.add(fill.getSize());
                if (wholeDay || !today(fill.getExecutedAt())) continue;
                if (!"USDT".equalsIgnoreCase(fill.getFeeCurrency()) || fill.getSignedFee() == null) throw unsettled();
                net = net.add(fill.getSignedFee());
                if (!entry) {
                    var move = fill.getPrice().subtract(trade.getEntryPrice());
                    if ("SHORT".equalsIgnoreCase(trade.getDirection())) move = move.negate();
                    net = net.add(move.multiply(fill.getSize()).multiply(instruments.rules(symbol).contractValue()));
                }
            }
            if (wholeDay) {
                net = net.add(trade.getRealizedPnlUsdt());
                includedFunding.add(new Window(symbol, trade.getOpenedAt(), trade.getClosedAt()));
                return;
            }
            BigDecimal remaining = trade.getContractSize().subtract(exited);
            if (closed) {
                if (remaining.signum() != 0 || trade.getFundingFeeUsdt() == null) throw unsettled();
                overnightFunding.merge(new Window(symbol, trade.getOpenedAt(), trade.getClosedAt()),
                        trade.getFundingFeeUsdt(), BigDecimal::add);
                return;
            }
            if (remaining.signum() <= 0 || trade.getInitialStopPrice() == null || trade.getExitPolicyJson() == null)
                throw unsettled();
            var loss = SingleSymbolEntryRisk.lossPerContract(trade.getEntryPrice(), trade.getInitialStopPrice(),
                    ExitPolicy.fromJson(trade.getExitPolicyJson()), instruments.rules(symbol));
            reserve(symbol, loss.multiply(remaining));
        }

        void ordinary(String mode, List<ClosePositionRecordEntity> receipts, List<TradeFillEntity> rows) {
            Map<Key, String> adopted = new HashMap<>();
            Map<String, ClosePositionRecordEntity> closed = new HashMap<>();
            for (var receipt : receipts) {
                String id = receipt.getPendingOrderId();
                if (receipt.getSingleSymbolAgentId() != null || blank(id)) continue;
                if (!mode.equals(receipt.getExchangeMode())) {
                    if ("UNKNOWN".equals(receipt.getExchangeMode()) && today(receipt.getUpdatedAt())) throw unknown();
                    continue;
                }
                closed.put(id, receipt);
                if (!blank(receipt.getCloseOrderId()))
                    adopted.merge(new Key(receipt.getInstId(), receipt.getCloseOrderId()), id,
                            (a, b) -> a.equals(b) ? a : "");
            }
            Set<String> overlap = new HashSet<>();
            for (var fill : rows) {
                Key order = new Key(fill.getInstId(), fill.getOrdId());
                String id = fill.getPendingOrderId();
                if (blank(id)) id = adopted.get(order);
                if ("".equals(id) && today(fill.getFillTime())) throw unsettled();
                if (blank(id) && blank(fill.getTradePlanId())) continue;
                if (blank(id)) id = "plan:" + fill.getTradePlanId();
                if (fixedOrders.contains(order)) overlap.add(id);
                if (!seenFills.add(new Key(fill.getInstId(), fill.getTradeId()))) continue;
                lifecycle.computeIfAbsent(id, ignored -> new ArrayList<>()).add(fill);
            }
            overlap.forEach(lifecycle::remove);
            lifecycle.forEach((id, facts) -> {
                for (var fill : facts) {
                    if (!today(fill.getFillTime())) continue;
                    if (fill.getFillPnl() == null || fill.getFee() == null
                            || !"USDT".equalsIgnoreCase(fill.getFeeCurrency())) throw unsettled();
                    managed.add(fill.getInstId());
                    net = net.add(fill.getFillPnl()).add(fill.getFee());
                }
            });
            closed.forEach((id, receipt) -> {
                if (overlap.contains(id)) return;
                var facts = lifecycle.getOrDefault(id, List.of());
                if (facts.stream().noneMatch(f -> today(f.getFillTime()))) {
                    if (facts.isEmpty() && today(receipt.getUpdatedAt())) throw unsettled();
                    settled.add(id);
                    return;
                }
                if (!SettledProfitService.completeLifecycle(receipt, facts)) throw unsettled();
                settled.add(id);
                Instant first = facts.stream().map(TradeFillEntity::getFillTime).min(Instant::compareTo).orElseThrow();
                Instant last = facts.stream().map(TradeFillEntity::getFillTime).max(Instant::compareTo).orElseThrow();
                if (today(first)) {
                    net = net.add(receipt.getFundingFee());
                    includedFunding.add(new Window(receipt.getInstId(), first, last));
                } else {
                    overnightFunding.merge(new Window(receipt.getInstId(), first, last),
                            receipt.getFundingFee(), BigDecimal::add);
                }
            });
        }

        void funding(List<AccountBillEntity> rows) {
            // A lifetime total cannot be assigned to the close day. Require the bill history to tie out.
            overnightFunding.forEach((window, expected) -> {
                var total = rows.stream().filter(b -> "FUNDING".equals(b.getCategory()) && window.covers(b))
                        .map(AccountBillEntity::getPnl).reduce(ZERO, BigDecimal::add);
                if (total.compareTo(expected) != 0) throw unsettled();
            });
            Set<String> seenBills = new HashSet<>();
            for (var bill : rows) {
                if (!today(bill.getBillTime()) || !"FUNDING".equals(bill.getCategory())
                        || !managed.contains(bill.getInstId()) || !seenBills.add(bill.getBillId())) continue;
                if (includedFunding.stream().anyMatch(window -> window.covers(bill))) continue;
                if (bill.getPnl() == null || !"USDT".equalsIgnoreCase(bill.getCurrency())) throw unsettled();
                net = net.add(bill.getPnl());
            }
        }

        void reservations(String owner, String mode, String currentEntry) {
            var modes = List.of(mode, "UNKNOWN");
            Map<String, PendingOrderEntity> active = new HashMap<>();
            for (var row : orders.findByUserNameAndExchangeModeInAndStatusNotIn(owner, modes,
                    List.of("CREATED", "PENDING_CONFIRM", "CANCELLED", "EXPIRED",
                            "FAILED", "CLOSED"))) {
                if (settled.contains(row.getId())) continue;
                if ("REJECTED".equals(row.getStatus()) || "ENTRY_TIMEOUT_CANCELLED".equals(row.getStatus())) {
                    if (row.mayHaveBeenSubmitted() && (!mode.equals(row.getExchangeMode())
                            || "REJECTED".equals(row.getStatus()) || lifecycle.containsKey(row.getId()))) {
                        throw new Incomplete("ACCOUNT_ENTRY_UNRESOLVED");
                    }
                    continue;
                }
                if (row.getId().equals(currentEntry)) continue;
                if (!mode.equals(row.getExchangeMode())) {
                    if (Set.of("BUDGET_RESERVED", "CONFIRMING", "CONFIRMED").contains(row.getStatus())
                            && row.getUpdatedAt() != null && row.getUpdatedAt().isBefore(start)) continue;
                    throw unknown();
                }
                if (Set.of("CLOSE_SUBMITTED", "CLOSED_RECONCILING").contains(row.getStatus())) throw unsettled();
                active.put(row.getId(), row);
            }
            for (var claim : claims.findByUserNameAndExchangeModeInAndOutcomeRecordedFalse(owner, modes)) {
                String id = claim.getEntryKey();
                if (id.equals(currentEntry) || settled.contains(id)) continue;
                var row = active.remove(id);
                if (row == null) {
                    var terminal = orders.findById(id).orElse(null);
                    if (terminal != null && owner.equals(terminal.getUserName())
                            && claim.getExchangeMode().equals(terminal.getExchangeMode())) {
                        if ("CLOSED".equals(terminal.getStatus()) && today(terminal.getUpdatedAt())) throw unsettled();
                        if ("CLOSED".equals(terminal.getStatus()) || Set.of("CANCELLED", "EXPIRED", "FAILED",
                                "REJECTED", "ENTRY_TIMEOUT_CANCELLED").contains(terminal.getStatus())) continue;
                    }
                    throw unsettled();
                }
                if (!mode.equals(claim.getExchangeMode())) throw unknown();
                reserveOrder(row, claim.getReservedLossUsdt());
            }
            for (var row : active.values()) {
                if (!Set.of("BUDGET_RESERVED", "CONFIRMING", "CONFIRMED").contains(row.getStatus()))
                    reserveOrder(row, null);
            }
        }

        void reserveOrder(PendingOrderEntity row, BigDecimal loss) {
            var order = row.toDomain();
            var plan = order.canonicalExecutablePlan();
            if (loss == null || loss.signum() <= 0) {
                if (plan == null || plan.risk() == null) throw unsettled();
                loss = plan.risk().estimatedNetStopLossAmount();
            }
            var facts = lifecycle.getOrDefault(row.getId(), List.of());
            if (!facts.isEmpty() && !Set.of("SUBMITTING", "SUBMITTED", "UNKNOWN_SUBMIT_STATUS").contains(row.getStatus())) {
                BigDecimal entered = ZERO;
                BigDecimal exited = ZERO;
                for (var fill : facts) {
                    if (fill.getFillSize() == null || fill.getFillSize().signum() <= 0
                            || !("buy".equalsIgnoreCase(fill.getSide()) || "sell".equalsIgnoreCase(fill.getSide())))
                        throw unsettled();
                    if (order.side().equalsIgnoreCase(fill.getSide())) entered = entered.add(fill.getFillSize());
                    else exited = exited.add(fill.getFillSize());
                }
                var quantity = order.executableContractQuantity();
                if (quantity == null || quantity.signum() <= 0 || loss == null || entered.compareTo(quantity) > 0
                        || entered.compareTo(exited) <= 0) throw unsettled();
                // Protection can be live while the unfilled entry remainder is still working.
                boolean terminal = entered.compareTo(quantity) == 0;
                if (!terminal && !blank(order.externalOrderId())) {
                    var entry = exchangeOrders.findFirstByUserNameAndOkxOrdIdAndExchangeMode(
                            row.getUserName(), order.externalOrderId(), row.getExchangeMode()).orElse(null);
                    terminal = entry != null && !entry.isReduceOnly() && row.getId().equals(entry.getPendingOrderId())
                            && ("CANCELED".equals(entry.getStatus()) || "PARTIALLY_FILLED_CANCELED".equals(entry.getStatus()))
                            && entry.getFilledSize() != null && entered.compareTo(entry.getFilledSize()) == 0;
                }
                var remaining = (terminal ? entered : quantity).subtract(exited);
                loss = loss.multiply(remaining).divide(quantity, 12, RoundingMode.CEILING);
            }
            reserve(row.getInstId(), loss);
        }

        void reserve(String symbol, BigDecimal amount) {
            if (amount == null || amount.signum() <= 0 || blank(symbol)) throw unsettled();
            managed.add(symbol);
            reserved.merge(symbol, amount, BigDecimal::add);
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    public static final class Incomplete extends IllegalStateException {
        private Incomplete(String message) { super(message); }
    }

    private static Incomplete unknown() { return new Incomplete("ENTRY_EXCHANGE_MODE_UNKNOWN"); }
    private static Incomplete unsettled() { return new Incomplete("DAILY_RISK_PRIOR_CLOSE_UNSETTLED"); }
}

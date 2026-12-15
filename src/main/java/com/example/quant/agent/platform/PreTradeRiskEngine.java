package com.example.quant.agent.platform;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.common.TradingDayResolver;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.tradeplan.PlanExecutionRisk;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Final gate for both entry paths. Read the committed intent under the shared account lock. */
@Service
public class PreTradeRiskEngine {
    private final AccountRiskGuardService guard;
    private final AccountSnapshotService accounts;
    private final PositionSnapshotService positions;
    @org.springframework.beans.factory.annotation.Autowired
    private com.example.quant.ledger.AccountBillLedgerService bills;
    private final LedgerPnlService ledger;
    private final AccountDayRisk dayRisk;
    private final PendingOrderRepository orders;
    private final TradingAgentRepository agents;
    private final SingleSymbolTradeRecordRepository trades;
    private final OkxInstrumentRulesProvider instruments;
    private final SingleSymbolProperties single;
    private final ContractProperties limits;
    private final BigDecimal singleRate;
    private final ObjectMapper mapper;

    public PreTradeRiskEngine(AccountRiskGuardService guard, AccountSnapshotService accounts,
            PositionSnapshotService positions, LedgerPnlService ledger, AccountDayRisk dayRisk,
            PendingOrderRepository orders, TradingAgentRepository agents, SingleSymbolTradeRecordRepository trades,
            OkxInstrumentRulesProvider instruments,
            SingleSymbolProperties single, ContractProperties limits, AgentProperties config, ObjectMapper mapper) {
        this.guard = guard;
        this.accounts = accounts;
        this.positions = positions;
        this.ledger = ledger;
        this.dayRisk = dayRisk;
        this.orders = orders;
        this.agents = agents;
        this.trades = trades;
        this.instruments = instruments;
        this.single = single;
        this.limits = limits;
        this.singleRate = SingleSymbolEntryRisk.lossRate(limits, config);
        this.mapper = mapper;
    }

    public void requireEntriesEnabled() {
        guard.requireEntriesEnabled();
    }

    public void verify(Map<String, Object> payload, TradingMode mode) {
        requireEntriesEnabled();
        String owner = AuthUserContext.currentUsername().filter(s -> !s.isBlank())
                .orElseThrow(() -> new IllegalStateException("ENTRY_OWNER_MISSING"));
        require(mode != null && mode.writesEnabled(), "TRADING_MODE_DISABLED");
        require(payload.get("clOrdId") instanceof String id && !id.isBlank(), "ENTRY_ID_REQUIRED");
        String symbol = (String) payload.get("instId");
        require(symbol != null && symbol.endsWith("-USDT-SWAP"), "ENTRY_INSTRUMENT_UNKNOWN");
        OkxInstrumentRules rules = instruments.rules(symbol);
        require(rules != null && symbol.equals(rules.instId()), "ENTRY_RULES_UNKNOWN");
        LocalDate day = LocalDate.now(TradingDayResolver.BUSINESS_ZONE);
        Entry entry = committedEntry(owner, payload, mode, rules, day);
        entry.match(payload);
        var pnl = ledger.summary(owner);
        require(pnl != null && "EXCHANGE_RECENT_LEDGER".equals(pnl.dataQuality())
                && pnl.todayNetRealizedPnl() != null, "DAILY_LEDGER_SYNC_REQUIRED");
        var open = positions.verifiedRiskPositions();
        if (open.stream().anyMatch(position -> new BigDecimal(position.size()).signum() != 0)) {
            bills.refreshFunding(owner, mode.name(), day.atStartOfDay(TradingDayResolver.BUSINESS_ZONE).toInstant());
        }
        var snapshot = dayRisk.read(owner, mode.name(), day, entry.entryKey);
        BigDecimal realized = snapshot.realized();
        BigDecimal equity = accounts.verifiedEquity();
        BigDecimal base = entry.agentEquity == null ? equity : equity.min(entry.agentEquity);
        require(singleRate.signum() > 0 && singleRate.compareTo(BigDecimal.ONE) <= 0
                && entry.loss.signum() > 0 && entry.loss.compareTo(base.multiply(singleRate)) <= 0,
                "ENTRY_SINGLE_LOSS_LIMIT");
        BigDecimal notional = entry.size.multiply(rules.contractValue());
        if (!rules.contractValueInQuoteCurrencyForAudit()) notional = notional.multiply(entry.price);
        var decision = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                symbol, entry.side, notional, equity, realized, open));
        require(decision.allowed(), decision.rejectCode());
        var floatingLoss = new java.util.HashMap<String, BigDecimal>();
        for (var position : open) {
            if (new BigDecimal(position.size()).signum() == 0) continue;
            if (symbol.equalsIgnoreCase(position.instId())) {
                require(entry.fixed == null && limits.allowAddPosition(), "ENTRY_SYMBOL_ALREADY_HELD");
            }
            require(snapshot.reservations().containsKey(position.instId()), "POSITION_STOP_RISK_UNKNOWN");
            floatingLoss.merge(position.instId(), position.unrealizedPnl().min(BigDecimal.ZERO).abs(), BigDecimal::add);
        }
        BigDecimal committed = snapshot.lossWithPositions(floatingLoss);
        require(limits.maxDailyLossRate() != null && entry.loss.add(committed)
                .compareTo(equity.multiply(limits.maxDailyLossRate())) <= 0, "ENTRY_DAILY_LOSS_LIMIT");
        requireEntriesEnabled();
        require(LocalDate.now(TradingDayResolver.BUSINESS_ZONE).equals(day),
                "RISK_DAY_CHANGED");
        entry.requireFresh();
    }

    private Entry committedEntry(String owner, Map<String, Object> payload, TradingMode mode, OkxInstrumentRules rules,
                                 LocalDate day) {
        Entry entry = null;
        for (var row : orders.findByUserNameAndStatusIn(owner,
                List.of("SUBMITTING", "UNKNOWN_SUBMIT_STATUS", "SUBMITTED"))) {
            if (otherExchange(row.getExchangeMode(), mode)) continue;
            require(mode.name().equals(row.getExchangeMode()), "ENTRY_EXCHANGE_MODE_UNKNOWN");
            var order = row.toDomain();
            require(entry == null && order.status() == OrderStatus.SUBMITTING
                    && payload.get("clOrdId").equals(order.clientOrderId()), "ACCOUNT_ENTRY_UNRESOLVED");
            require(order.userConfirmed(), "ENTRY_NOT_CONFIRMED");
            var plan = order.canonicalExecutablePlan();
            require(plan != null && plan.accepted() && plan.instId().equals(order.instId())
                    && plan.entry().executableContractQuantity().compareTo(order.executableContractQuantity()) == 0,
                    "ENTRY_PLAN_MISMATCH");
            var risk = plan.risk();
            boolean market = "market".equalsIgnoreCase(order.orderType());
            require(risk != null && risk.estimatedNetStopLossAmount() != null
                    && (!market || risk.quoteTime() != null), "ENTRY_RISK_ESTIMATE_MISSING");
            entry = new Entry(order.id().toString(), order.instId(), order.side(), order.tdMode(), order.orderType(),
                    order.executableContractQuantity(), risk.estimatedEntryPrice(),
                    market ? null : plan.entry().normalizedEntryPrice(), plan.stopLoss().normalizedPrice(),
                    risk.estimatedNetStopLossAmount(), null, risk.quoteTime(), null, order.expireAt());
        }
        for (var agent : agents.findByUserNameOrderByUpdatedAtDesc(owner)) {
            if (agent.getPendingEntryJson() == null) continue;
            SingleSymbolLiveEntry.Intent intent;
            try {
                intent = mapper.readValue(agent.getPendingEntryJson(), SingleSymbolLiveEntry.Intent.class);
            } catch (Exception ex) {
                throw new IllegalStateException("ENTRY_INTENT_UNREADABLE", ex);
            }
            if (otherExchange(intent.exchangeMode(), mode)) continue;
            require(entry == null && payload.get("clOrdId").equals(intent.id()), "ACCOUNT_ENTRY_UNRESOLVED");
            require(single.enabled() && single.allowedTradingMode() == mode
                    && agent.getMode() == TradingAgentMode.SINGLE_SYMBOL && agent.getRunMode() == TradingAgentRunMode.AUTO
                    && agent.getStatus() == TradingAgentStatus.RUNNING && !agent.isExitOnly()
                    && (agent.getActivePositionSide() == null || agent.getActivePositionSide().isBlank())
                    && intent.symbol().equalsIgnoreCase(agent.getActiveSymbol())
                    && (agent.getNextTradeAt() == null || !Instant.now().isBefore(agent.getNextTradeAt())),
                    "SINGLE_SYMBOL_ENTRY_DISABLED");
            FixedSymbolExchangeScope.requireMode(intent.exchangeMode(), mode);
            require("long".equals(intent.side()) || "short".equals(intent.side()), "ENTRY_SIDE_UNKNOWN");
            var loss = SingleSymbolEntryRisk.lossPerContract(intent.price(), intent.sl(),
                    ExitPolicy.fromJson(intent.exitPolicyJson()), rules).multiply(intent.size());
            BigDecimal agentEquity = SingleSymbolEntryRisk.exchangeEquity(agent, trades, mode);
            checkAgentDay(owner, agent, mode, day, loss, agentEquity);
            entry = new Entry(null, intent.symbol(), "long".equals(intent.side()) ? "buy" : "sell", "isolated",
                    intent.makerPrice() == null ? "market" : "post_only", intent.size(), intent.price(),
                    intent.makerPrice(), intent.sl(), loss, agentEquity, null, intent, null);
        }
        require(entry != null, "ENTRY_INTENT_MISSING");
        return entry;
    }

    private void checkAgentDay(String owner, TradingAgentEntity agent, TradingMode mode, LocalDate day,
                               BigDecimal loss, BigDecimal agentEquity) {
        Instant start = day.atStartOfDay(TradingDayResolver.BUSINESS_ZONE).toInstant();
        BigDecimal net = BigDecimal.ZERO;
        for (var trade : trades.closedForDailyRisk(owner, agent.getId(), mode.name(), start)) {
            require(trade.getRealizedPnlUsdt() != null, "AGENT_DAILY_PNL_UNKNOWN");
            net = net.add(trade.getRealizedPnlUsdt());
        }
        BigDecimal pct = agent.getMaxDailyLossPct();
        BigDecimal startingEquity = agentEquity.subtract(net);
        require(pct != null && pct.signum() > 0 && loss.add(net.min(BigDecimal.ZERO).abs())
                .compareTo(startingEquity.multiply(pct.movePointLeft(2))) <= 0, "AGENT_DAILY_LOSS_LIMIT");
    }

    private static boolean otherExchange(String stored, TradingMode current) {
        return ("LIVE".equals(stored) || "DEMO".equals(stored)) && !current.name().equals(stored);
    }

    private record Entry(String entryKey, String symbol, String side, String marginMode, String type, BigDecimal size,
                         BigDecimal price, BigDecimal limit, BigDecimal stop, BigDecimal loss,
                         BigDecimal agentEquity, Instant quote, SingleSymbolLiveEntry.Intent fixed, Instant expires) {
        void match(Map<String, Object> payload) {
            boolean buy = "buy".equals(side);
            require((buy || "sell".equals(side)) && symbol.equals(payload.get("instId"))
                    && side.equals(payload.get("side")) && marginMode.equals(payload.get("tdMode"))
                    && (!payload.containsKey("posSide") || (buy ? "long" : "short").equals(payload.get("posSide")))
                    && type.equalsIgnoreCase((String) payload.get("ordType"))
                    && size.signum() > 0 && matches(size, payload.get("sz"))
                    && (limit == null ? !payload.containsKey("px") : matches(limit, payload.get("px"))),
                    "ENTRY_PAYLOAD_MISMATCH");
            require(price != null && price.signum() > 0 && stop.signum() > 0
                    && (buy ? stop.compareTo(price) < 0 : stop.compareTo(price) > 0)
                    && payload.get("attachAlgoOrds") instanceof List<?> legs && legs.size() == 1
                    && legs.get(0) instanceof Map<?, ?> leg && matches(stop, leg.get("slTriggerPx"))
                    && "-1".equals(leg.get("slOrdPx")) && (fixed == null || "mark".equals(leg.get("slTriggerPxType"))),
                    "ENTRY_STOP_MISMATCH");
        }

        void requireFresh() {
            if (fixed != null) {
                SingleSymbolEntryRisk.requireFreshTimestamp(fixed.bookTime(), "ENTRY_BOOK_STALE");
                SingleSymbolEntryRisk.requireFreshTimestamp(fixed.markTime(), "ENTRY_MARK_STALE");
            } else {
                Instant now = Instant.now();
                require(expires != null && now.isBefore(expires), "ENTRY_ORDER_EXPIRED");
                if ("market".equalsIgnoreCase(type))
                    require(PlanExecutionRisk.isFreshMarketQuote(quote, now), "MARKET_EXECUTION_BOOK_STALE");
            }
        }

        private static boolean matches(BigDecimal expected, Object actual) {
            return actual != null && expected.compareTo(new BigDecimal(actual.toString())) == 0;
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}

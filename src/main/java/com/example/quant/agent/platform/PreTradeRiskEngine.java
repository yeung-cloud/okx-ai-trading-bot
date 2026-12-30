package com.example.quant.agent.platform;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.common.TradingDayResolver;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.latency.ExecutionSpan;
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
import java.util.ArrayList;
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
    private PreTradeRiskSnapshots observations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureObservations(PreTradeRiskSnapshots observations) {
        this.observations = observations;
    }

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
        com.example.quant.system.SystemControlService.requireCurrentAutoEntry();
        AgentEntryGuard.requireUnchanged(agents);
    }

    public record Approval(Map<String, Object> facts, Runnable recheck) {}

    public Approval verify(Map<String, Object> payload, TradingMode mode) {
        requireEntriesEnabled();
        String owner = AuthUserContext.currentUsername().filter(s -> !s.isBlank())
                .orElseThrow(() -> new IllegalStateException("ENTRY_OWNER_MISSING"));
        require(mode != null && mode.writesEnabled(), "TRADING_MODE_DISABLED");
        require(payload.get("clOrdId") instanceof String id && !id.isBlank(), "ENTRY_ID_REQUIRED");
        String symbol = (String) payload.get("instId");
        require(symbol != null && symbol.endsWith("-USDT-SWAP"), "ENTRY_INSTRUMENT_UNKNOWN");
        // The projection is diagnostic only. Every verification below uses this round's
        // committed intent, exchange observations and durable facts regardless of cache state.
        var ticket = observe(owner, mode, symbol);
        long started = System.nanoTime();
        OkxInstrumentRules rules = instruments.rules(symbol);
        ExecutionSpan.stage("risk_rules", System.nanoTime() - started);
        require(rules != null && symbol.equals(rules.instId()), "ENTRY_RULES_UNKNOWN");
        LocalDate day = LocalDate.now(TradingDayResolver.BUSINESS_ZONE);
        started = System.nanoTime();
        Entry entry = committedEntry(owner, payload, mode, rules, day);
        entry.match(payload);
        ExecutionSpan.stage("risk_intent", System.nanoTime() - started);
        started = System.nanoTime();
        var pnl = ledger.summary(owner);
        ExecutionSpan.stage("risk_ledger", System.nanoTime() - started);
        require(pnl != null && "EXCHANGE_RECENT_LEDGER".equals(pnl.dataQuality())
                && pnl.todayNetRealizedPnl() != null, "DAILY_LEDGER_SYNC_REQUIRED");
        var verified = readFinalRiskObservations(owner);
        var open = verified.positions();
        AgentEntryGuard.requireCapacity(symbol,entry.entryKey,open);
        boolean hasExposure = open.stream().anyMatch(position -> new BigDecimal(position.size()).signum() != 0);
        if (hasExposure) {
            started = System.nanoTime();
            bills.refreshFunding(owner, mode.name(), day.atStartOfDay(TradingDayResolver.BUSINESS_ZONE).toInstant());
            ExecutionSpan.stage("risk_funding", System.nanoTime() - started);
        }
        started = System.nanoTime();
        var snapshot = dayRisk.read(owner, mode.name(), day, entry.entryKey);
        ExecutionSpan.stage("risk_day", System.nanoTime() - started);
        BigDecimal realized = snapshot.realized();
        var funds = finalFunds(verified.prefetched(), hasExposure);
        require(funds != null && funds.equity() != null && funds.equity().signum() > 0,
                "ACCOUNT_EQUITY_UNAVAILABLE");
        BigDecimal equity = funds.equity();
        BigDecimal base = entry.agentEquity == null ? equity : equity.min(entry.agentEquity);
        require(singleRate.signum() > 0 && singleRate.compareTo(BigDecimal.ONE) <= 0
                && entry.loss.signum() > 0, "ENTRY_SINGLE_LOSS_LIMIT");
        BigDecimal singleBudget = base.multiply(singleRate);
        require(entry.loss.compareTo(singleBudget) <= 0, "ENTRY_SINGLE_LOSS_LIMIT");
        entry.requireFunds(funds, rules);
        BigDecimal notional = entry.size.multiply(rules.contractValue());
        if (!rules.contractValueInQuoteCurrencyForAudit()) notional = notional.multiply(entry.price);
        started = System.nanoTime();
        var exposure = workingNotional(snapshot, open);
        ExecutionSpan.stage("risk_exposure", System.nanoTime() - started);
        BigDecimal working = exposure.working;
        BigDecimal proposed = notional.add(working);
        var decision = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                symbol, entry.side, proposed, equity, realized, open));
        require(decision.allowed(), decision.rejectCode());
        BigDecimal gross = proposed;
        var floatingLoss = new java.util.HashMap<String, BigDecimal>();
        for (var position : exposure.active) {
            gross = gross.add(position.notionalUsd().abs());
            if (symbol.equalsIgnoreCase(position.instId())) {
                require(entry.fixed == null && limits.allowAddPosition(), "ENTRY_SYMBOL_ALREADY_HELD");
            }
            require(snapshot.reservations().containsKey(position.instId()), "POSITION_STOP_RISK_UNKNOWN");
            floatingLoss.merge(position.instId(), position.unrealizedPnl().min(BigDecimal.ZERO).abs(), BigDecimal::add);
        }
        BigDecimal committed = snapshot.lossWithPositions(floatingLoss);
        require(limits.maxDailyLossRate() != null, "ENTRY_DAILY_LOSS_LIMIT");
        BigDecimal dailyBudget = equity.multiply(limits.maxDailyLossRate());
        require(entry.loss.add(committed).compareTo(dailyBudget) <= 0, "ENTRY_DAILY_LOSS_LIMIT");
        requireEntriesEnabled();
        require(LocalDate.now(TradingDayResolver.BUSINESS_ZONE).equals(day),
                "RISK_DAY_CHANGED");
        entry.requireFresh();
        var facts = com.example.quant.agent.journal.DecisionJournal.fields(
                "rule", "risk-v1", "day", day, "dailyRate", limits.maxDailyLossRate(), "singleRate", singleRate,
                "equity", equity, "riskBase", base, "estimatedLoss", entry.loss, "committed", committed,
                "singleBudget", singleBudget, "dailyBudget", dailyBudget,
                "price", entry.price, "orderPrice", entry.limit, "stop", entry.stop, "size", entry.size,
                "notional", notional, "workingNotional", working, "projectedGross", gross,
                "accountLimits", guard.limits(), "leverage", entry.leverage,
                "quoteAt", entry.quote, "pendingId", entry.entryKey,
                "contractValue", rules.contractValue(), "lotSize", rules.lotSize(), "minSize", rules.minSize());
        if (ticket != null) {
            try {
                observations.record(ticket, day, snapshot, equity, singleBudget, dailyBudget, committed,
                        entry.loss, working, gross, pnl.funding(), entry.policy,
                        entry.fixed == null ? entry.quote : Instant.ofEpochMilli(entry.fixed.bookTime()), rules);
            } catch (RuntimeException unavailable) {
                // A diagnostic observation cannot deny an otherwise valid order.
            }
        }
        return new Approval(facts, () -> {
            require(AuthUserContext.currentUsername().filter(owner::equals).isPresent(), "ENTRY_OWNER_CHANGED");
            dayRisk.requireVerifiedFills(owner, mode.name());
            require(LocalDate.now(TradingDayResolver.BUSINESS_ZONE).equals(day), "RISK_DAY_CHANGED");
            entry.requireFresh();
        });
    }

    private record FinalObservations(List<PositionSummary> positions, DeferredFunds prefetched) {}
    private record DeferredFunds(AccountSnapshotService.VerifiedFunds value, RuntimeException failure) {}

    private AccountSnapshotService.VerifiedFunds finalFunds(DeferredFunds prefetched, boolean hasExposure) {
        if (prefetched != null) {
            if (prefetched.failure() != null) throw prefetched.failure();
            if (!hasExposure) return prefetched.value();
        }
        // Funding may have changed equity or available margin before the private feed catches up.
        // Never fall back to the earlier receipt if this post-ledger read fails.
        long started = System.nanoTime();
        try { return accounts.verifiedFunds(); }
        finally { ExecutionSpan.stage("risk_equity", System.nanoTime() - started); }
    }

    private FinalObservations readFinalRiskObservations(String owner) {
        if (!AuthUserContext.requiresBoundOkxAccount()) {
            long started = System.nanoTime();
            var open = positions.verifiedRiskPositions();
            ExecutionSpan.stage("risk_positions", System.nanoTime() - started);
            return new FinalObservations(open, null);
        }
        var parallel = SingleSymbolEntryRisk.readFinalPositionsAndFunds(
                owner, positions::verifiedRiskPositions, accounts::verifiedFunds);
        ExecutionSpan.stage("risk_positions", parallel.positionsNanos());
        ExecutionSpan.stage("risk_equity", parallel.fundsNanos());
        return new FinalObservations(parallel.positions(), new DeferredFunds(parallel.funds(), parallel.fundsFailure()));
    }

    private PreTradeRiskSnapshots.Ticket observe(String owner, TradingMode mode, String symbol) {
        try {
            return observations == null ? null : observations.begin(owner, mode, symbol);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private record Exposure(BigDecimal working, List<PositionSummary> active) {}

    private Exposure workingNotional(AccountDayRisk.Snapshot snapshot, List<PositionSummary> positions) {
        // A fill can land during the funding refresh. Reconcile the whole held quantity even when
        // the final fill (or a confirmed cancellation) has already removed the working remainder.
        var held = new java.util.HashMap<AccountDayRisk.Position, BigDecimal>();
        var unitValues = new java.util.HashMap<AccountDayRisk.Position, BigDecimal>();
        var active = new ArrayList<PositionSummary>(positions.size());
        for (var position : positions) {
            var size = new BigDecimal(position.size());
            if (size.signum() == 0) continue;
            active.add(position);
            String direction = "net".equalsIgnoreCase(position.posSide())
                    ? (size.signum() < 0 ? "short" : "long") : position.posSide();
            require("long".equalsIgnoreCase(direction) || "short".equalsIgnoreCase(direction),
                    "ENTRY_PARTIAL_POSITION_UNKNOWN");
            require(position.notionalUsd() != null && position.notionalUsd().signum() != 0,
                    "ENTRY_PARTIAL_NOTIONAL_UNKNOWN");
            var key = new AccountDayRisk.Position(position.instId(), "long".equalsIgnoreCase(direction) ? "buy" : "sell");
            held.merge(key, size.abs(), BigDecimal::add);
            unitValues.merge(key, position.notionalUsd().abs().divide(size.abs(), 18, java.math.RoundingMode.CEILING),
                    BigDecimal::max);
        }
        require(held.keySet().equals(snapshot.holdings().keySet()), "ENTRY_PARTIAL_POSITION_UNKNOWN");
        held.forEach((key, size) -> require(size.compareTo(snapshot.holdings().get(key)) == 0,
                "ENTRY_PARTIAL_POSITION_UNKNOWN"));
        BigDecimal result = BigDecimal.ZERO;
        for (var remainder : snapshot.remainders()) {
            var rules = instruments.rules(remainder.symbol());
            var unit = unitValues.get(new AccountDayRisk.Position(remainder.symbol(), remainder.side()));
            if (rules == null || unit == null || !remainder.symbol().equals(rules.instId())
                    || rules.contractValue() == null || rules.contractValue().signum() <= 0
                    || remainder.price() == null || remainder.price().signum() <= 0
                    || remainder.held() == null || remainder.held().signum() <= 0
                    || remainder.unfilled() == null || remainder.unfilled().signum() <= 0) {
                throw new IllegalStateException("ENTRY_PARTIAL_NOTIONAL_UNKNOWN");
            }
            BigDecimal perContract = rules.contractValue();
            if (!rules.contractValueInQuoteCurrencyForAudit()) perContract = perContract.multiply(remainder.price());
            result = result.add(perContract.max(unit).multiply(remainder.unfilled()));
        }
        return new Exposure(result, active);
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
                    risk.estimatedNetStopLossAmount(), null, risk.quoteTime(), null, order.expireAt(), order.leverage(),
                    null, new Margin(order.marginAmount(), plan.entry().normalizedEntryPrice(), risk.requiredAvailableUsdt()));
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
            var policy = ExitPolicy.fromJson(intent.exitPolicyJson());
            var loss = SingleSymbolEntryRisk.lossPerContract(intent.price(), intent.sl(), policy, rules).multiply(intent.size());
            BigDecimal agentEquity = SingleSymbolEntryRisk.exchangeEquity(agent, trades, mode);
            checkAgentDay(owner, agent, mode, day, loss, agentEquity);
            entry = new Entry(null, intent.symbol(), "long".equals(intent.side()) ? "buy" : "sell", "isolated",
                    intent.makerPrice() == null ? "market" : "post_only", intent.size(), intent.price(),
                    intent.makerPrice(), intent.sl(), loss, agentEquity, null, intent, null, intent.leverage(), policy, null);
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

    private record Margin(BigDecimal persisted, BigDecimal reference, BigDecimal requiredAvailable) {}

    private record Entry(String entryKey, String symbol, String side, String marginMode, String type, BigDecimal size,
                         BigDecimal price, BigDecimal limit, BigDecimal stop, BigDecimal loss,
                         BigDecimal agentEquity, Instant quote, SingleSymbolLiveEntry.Intent fixed, Instant expires,
                         int leverage, ExitPolicy policy, Margin margin) {
        void requireFunds(AccountSnapshotService.VerifiedFunds funds, OkxInstrumentRules rules) {
            require(leverage > 0, "ENTRY_MARGIN_UNKNOWN");
            BigDecimal available = fixed == null ? funds.availableUsdt() : funds.singleAvailableUsdt();
            require(available != null, "ENTRY_AVAILABLE_BALANCE_UNKNOWN");
            require(available.signum() > 0, "ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
            if (fixed != null) {
                // Repeat the original spendable-balance cap with the frozen fee and actual
                // contract quantity. Never replace, resize or reprice the committed intent.
                BigDecimal covered = SingleSymbolLiveEntry.size(rules, available, available, price, leverage,
                        policy.feePct().movePointLeft(2), size);
                require(covered.compareTo(size) >= 0, "ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
                return;
            }
            require(margin != null && margin.persisted != null && margin.persisted.signum() > 0
                    && margin.reference != null && margin.reference.signum() > 0, "ENTRY_MARGIN_UNKNOWN");
            // PlanExecutionRisk uses the higher price for margin even for shorts. The original
            // estimate may also include a higher observed bid that the risk price does not retain.
            // Cross multiply so a rounded-down quotient can never make an unfunded lot affordable.
            BigDecimal capacity = available.multiply(BigDecimal.valueOf(leverage));
            BigDecimal required = size.multiply(rules.contractValue()).multiply(price.max(margin.reference));
            if (rules.contractValueInQuoteCurrencyForAudit()) capacity = capacity.multiply(margin.reference);
            // New plans preserve the sizing-time fee bound. Legacy snapshots still undergo both
            // the persisted margin and the recomputed price/contract/leverage checks.
            if (margin.requiredAvailable != null) {
                require(margin.requiredAvailable.signum() > 0, "ENTRY_MARGIN_UNKNOWN");
                require(available.compareTo(margin.requiredAvailable) >= 0, "ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
            }
            require(available.compareTo(margin.persisted) >= 0 && capacity.compareTo(required) >= 0,
                    "ENTRY_AVAILABLE_BALANCE_INSUFFICIENT");
        }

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

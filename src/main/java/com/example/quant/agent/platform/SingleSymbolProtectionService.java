package com.example.quant.agent.platform;

import com.example.quant.account.PositionSideMatcher;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.okxtrade.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;

/** Reconciles one owned entry. Every placement has a committed intent before the OKX write. */
@Service
public class SingleSymbolProtectionService {
    private final SingleSymbolTradeRecordRepository records;
    private final SingleSymbolProtectionLegRepository legs;
    private final PositionSnapshotService positions;
    private final OkxInstrumentRulesProvider instruments;
    private final OkxOrderGateway gateway;
    private final TradingProperties trading;
    @org.springframework.beans.factory.annotation.Autowired private SingleSymbolYellowLight yellowLight;
    private final SingleSymbolLadderExecution ladder;
    private com.example.quant.account.PositionReconciliationService reconciliation;

    @org.springframework.beans.factory.annotation.Autowired
    void configurePositionOwnership(com.example.quant.account.PositionReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.example.quant.latency.ProtectionHeartbeat heartbeats;

    public SingleSymbolProtectionService(SingleSymbolTradeRecordRepository records, SingleSymbolProtectionLegRepository legs,
            PositionSnapshotService positions, OkxInstrumentRulesProvider instruments, OkxOrderGateway gateway,
            TradingProperties trading) {
        this.records = records;
        this.legs = legs;
        this.positions = positions;
        this.instruments = instruments;
        this.gateway = gateway;
        this.trading = trading;
        this.ladder = new SingleSymbolLadderExecution(records, legs, gateway);
    }

    @org.springframework.beans.factory.annotation.Autowired
    void configureMarkTouches(SingleSymbolMarkTouches touches) {
        ladder.markTouches = touches;
    }

    private SingleSymbolTradeRecordEntity owned(TradingAgentEntity agent, String symbol, boolean allowMissingActiveMarkers) {
        if (!trading.mode().writesEnabled() || agent.getRunMode() != TradingAgentRunMode.AUTO
                || agent.getMode() != TradingAgentMode.SINGLE_SYMBOL
                || !AuthUserContext.currentUsername().filter(agent.getUserName()::equals).isPresent())
            throw new IllegalStateException("Single-symbol protection requires the configured AUTO owner");
        var trade = records.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN")
                .filter(r -> symbol.equals(r.getSymbol()) && agent.getUserName().equals(r.getUserName())
                        && r.getOrderId() != null && (Objects.equals(r.getOrderId(), agent.getActiveOrderId())
                                || allowMissingActiveMarkers && agent.getActiveOrderId() == null)
                        && (r.getDirection().equalsIgnoreCase(agent.getActivePositionSide())
                                || allowMissingActiveMarkers && agent.getActivePositionSide() == null))
                .orElseThrow(() -> new IllegalStateException("Single-symbol open entry ownership unconfirmed"));
        FixedSymbolExchangeScope.requireMatch(trade.getExitPolicyJson(),trade.getExchangeMode(),trading.mode());
        return trade;
    }

    private JsonNode entry(SingleSymbolTradeRecordEntity trade) {
        String ref = trade.getOrderId();
        Map<String,String> key = Map.of("instId", trade.getSymbol(), ref.startsWith("SS") ? "clOrdId" : "ordId", ref);
        JsonNode order = row(gateway.queryOrder(key));
        String client = value(order, "clOrdId");
        if (!ref.equals(value(order, ref.startsWith("SS") ? "clOrdId" : "ordId"))
                || !(trade.getEntryClientId() == null ? client.startsWith("SS" + trade.getAgentId() + "T")
                        : client.equals(trade.getEntryClientId()))
                || !trade.getSymbol().equals(value(order,"instId"))
                || !("long".equalsIgnoreCase(trade.getDirection()) ? "buy" : "sell").equals(value(order,"side")))
            throw new IllegalStateException("Entry order identity mismatch");
        trade.setEntryClientId(client);
        return order;
    }

    boolean exitingMaker(TradingAgentEntity agent, String symbol, String client, boolean flat) {
        var trade = owned(agent, symbol, false);
        if (!Objects.equals(client,trade.getEntryClientId())) throw new IllegalStateException("Entry client ID mismatch");
        return flat || "EXIT_EXECUTION_PENDING".equals(trade.getProtectionStatus())
                || legs.findByTradeIdOrderByGenerationAsc(trade.getId()).stream()
                    .anyMatch(SingleSymbolLadderExecution::finalExit);
    }

    public void reconcile(TradingAgentEntity agent, String symbol) {
        SingleSymbolTradeRecordEntity trade = owned(agent, symbol, false);
        try {
            reconcile(trade,agent);
        } catch (RuntimeException ex) {
            status(trade, "RECONCILIATION_PENDING");
            throw ex;
        }
        if (heartbeats != null) heartbeats.fixed(agent.getUserName(),trading.mode().name(),trade.getId());
    }

    private void reconcile(SingleSymbolTradeRecordEntity trade, TradingAgentEntity agent) {
        String symbol = trade.getSymbol();
        PositionSummary pos = verifiedPosition(trade);
        String expectedMode = trading.mode() == TradingMode.DEMO ? "OKX_DEMO" : "OKX_REAL";
        if (!expectedMode.equals(pos.mode()) || !"isolated".equalsIgnoreCase(pos.marginMode()))
            throw new IllegalStateException("Position environment or margin mismatch");
        JsonNode entry = entry(trade);
        if (!pos.posSide().equalsIgnoreCase(value(entry,"posSide")))
            throw new IllegalStateException("Entry and position side mismatch");
        BigDecimal price = positive(entry,"avgPx"), filled = positive(entry,"accFillSz");
        BigDecimal remaining = new BigDecimal(pos.size()).abs();
        OkxInstrumentRules rules = instruments.rules(symbol);
        if (remaining.compareTo(filled) > 0 || pos.avgPrice() == null
                || price.subtract(pos.avgPrice()).abs().compareTo(rules.tickSize()) > 0)
            throw new IllegalStateException("Position quantity or cost does not match entry");
        if (rules.tickSize().signum() <= 0) throw new IllegalStateException("Exchange tick size unavailable");
        if (!"MANAGED".equalsIgnoreCase(pos.ownership()) && trade.getExitPolicyJson() != null
                && reconciliation != null && ("CLOSED".equals(pos.ownership()) || "NOT_RECONCILED".equals(pos.ownership()))) {
            BigDecimal priorExits = legs.findByTradeIdOrderByGenerationAsc(trade.getId()).stream()
                    .map(l -> l.confirmedFill).reduce(BigDecimal.ZERO,BigDecimal::add);
            var expected = filled.subtract(priorExits);
            if (remaining.compareTo(expected) != 0)
                throw new IllegalStateException("Cannot attribute entire position to the owned entry");
            pos = reconciliation.confirmSingleSymbolEntry(trade.getUserName(),agent.getId(),trade.getOrderId(),trade.getDirection(),pos);
            if (!expectedMode.equals(pos.mode()) || !pos.posSide().equalsIgnoreCase(value(entry,"posSide"))
                    || expected.compareTo(new BigDecimal(pos.size()).abs()) != 0 || pos.avgPrice() == null
                    || price.subtract(pos.avgPrice()).abs().compareTo(rules.tickSize()) > 0)
                throw new IllegalStateException("Exchange position changed during ownership confirmation");
        }
        if (!"MANAGED".equalsIgnoreCase(pos.ownership()))
            throw new IllegalStateException("Position ownership unconfirmed");
        boolean isLong = "long".equalsIgnoreCase(trade.getDirection());
        BigDecimal yellowStop = yellowLight == null ? null : yellowLight.stop(trade.getId());
        if (trade.getExitPolicyJson() != null) {
            ladder.reconcile(trade, pos, entry, rules, pending(symbol), yellowStop);
            return;
        }
        if (trade.getInitialRisk() == null) {
            BigDecimal plannedStop = trade.getSlPrice();
            if (plannedStop == null) throw new IllegalStateException("Initial stop unavailable");
            BigDecimal risk = isLong ? price.subtract(plannedStop) : plannedStop.subtract(price);
            if (risk.signum() <= 0 && trade.getEntryPrice() != null) risk = trade.getEntryPrice().subtract(plannedStop).abs();
            if (risk.signum() <= 0 && agent.getSlPct() != null)
                risk = price.multiply(agent.getSlPct()).movePointLeft(2);
            if (risk.signum() <= 0) throw new IllegalStateException("Initial risk unavailable");
            trade.setInitialRisk(risk);
        }
        BigDecimal risk = trade.getInitialRisk();
        BigDecimal signedRisk = isLong ? risk : risk.negate();
        trade.setEntryPrice(price);
        trade.setContractSize(filled);
        trade.setTpPrice(rules.normalizePrice(price.add(signedRisk)));
        trade.setTp2Price(rules.normalizePrice(price.add(signedRisk.multiply(BigDecimal.valueOf(2)))));
        records.saveAndFlush(trade);

        List<JsonNode> pending = pending(symbol);
        List<SingleSymbolProtectionLeg> all = legs.findByTradeIdOrderByGenerationAsc(trade.getId());
        Map<String,JsonNode> active = new HashMap<>();
        RuntimeException targetReadFailure = null;
        for (SingleSymbolProtectionLeg leg : all) {
            if (leg.terminal && !SingleSymbolSystemExit.unresolvedLegacyClose(leg)) continue;
            try {
                refresh(trade, leg, pending, active, pos.posSide());
            } catch (RuntimeException ex) {
                if ("S".equals(leg.role)) throw ex;
                targetReadFailure = ex;
            }
        }
        BigDecimal knownClosed = all.stream().map(l -> l.confirmedFill).reduce(BigDecimal.ZERO,BigDecimal::add);
        if (remaining.add(knownClosed).compareTo(filled) > 0) {
            status(trade,"AWAITING_POSITION_UPDATE");
            return;
        }
        JsonNode attached = attachment(trade,entry,pending,pos.posSide(),false);
        JsonNode separateStop = active.get("S");
        boolean legacyCombined = attached != null && decimal(attached,"tpTriggerPx").signum() > 0;
        JsonNode stop = separateStop != null ? separateStop : attached;
        BigDecimal currentStop = stop == null ? BigDecimal.ZERO : decimal(stop,"slTriggerPx");
        trade.setConfirmedStopPrice(currentStop.signum() > 0 ? currentStop : null);
        BigDecimal pSize = rules.floorToLot(filled.multiply(new BigDecimal("0.4")));
        BigDecimal qSize = rules.floorToLot(filled.multiply(new BigDecimal("0.3")));
        BigDecimal min = rules.minSize().divide(rules.lotSize(),0,java.math.RoundingMode.UP).multiply(rules.lotSize());
        pSize = filled.compareTo(min.multiply(BigDecimal.valueOf(2))) >= 0 ? pSize.max(min) : BigDecimal.ZERO;
        qSize = filled.subtract(pSize).compareTo(min.multiply(BigDecimal.valueOf(2))) >= 0 ? qSize.max(min) : BigDecimal.ZERO;
        BigDecimal pFilled = total(all,"P"), qFilled = total(all,"Q");
        int stage = pFilled.signum() > 0 && pSize.subtract(pFilled).compareTo(min) < 0
                && !outstanding(all,"P") ? 1 : 0;
        if (stage == 1 && qFilled.signum() > 0 && qSize.subtract(qFilled).compareTo(min) < 0
                && !outstanding(all,"Q")) stage = 2;
        BigDecimal mark = pos.markPrice();
        if (pSize.signum() == 0 && crossed(mark,trade.getTpPrice(),isLong)) stage = 1;
        if (qSize.signum() == 0 && stage >= 1 && crossed(mark,trade.getTp2Price(),isLong)) stage = 2;
        stage = Math.max(stage,trade.getProtectionStage());
        trade.setProtectionStage(stage);
        // Two taker executions at the engine's 5 bp fee estimate.
        BigDecimal fee = new BigDecimal("0.0005");
        BigDecimal entryCost = price.multiply(isLong ? BigDecimal.ONE.add(fee) : BigDecimal.ONE.subtract(fee));
        BigDecimal exitFactor = isLong ? BigDecimal.ONE.subtract(fee) : BigDecimal.ONE.add(fee);
        BigDecimal breakEven = entryCost.divide(exitFactor.multiply(rules.tickSize()),0,
                isLong ? java.math.RoundingMode.CEILING : java.math.RoundingMode.FLOOR).multiply(rules.tickSize());
        BigDecimal desired = stage == 0 ? price.subtract(signedRisk) : breakEven;
        if (stage == 2) {
            desired = price.add(signedRisk);
            if (mark != null && mark.signum() > 0) {
                BigDecimal trail = mark.subtract(signedRisk);
                desired = isLong ? desired.max(trail) : desired.min(trail);
            }
        }
        if (currentStop.signum() > 0) desired = isLong ? desired.max(currentStop) : desired.min(currentStop);
        desired = rules.normalizePrice(SingleSymbolLadderExecution.tighter(desired, yellowStop, isLong));
        if (stop == null || currentStop.signum() <= 0 || legacyCombined && separateStop == null) {
            status(trade,"AWAITING_STOP_CONFIRMATION");
            if (!outstanding(all,"S"))
                submit(trade,pos,all,"S",remaining,desired,crossed(mark, desired, !isLong));
            return;
        }
        if (crossed(mark,desired,!isLong) && !crossed(mark,currentStop,!isLong)) {
            // The new stage was confirmed after a fast reversal. The tighter stop has already
            // been crossed. Keep the old stop working until a reduce-only market exit is observed.
            status(trade,"EXIT_EXECUTION_PENDING");
            if (!outstanding(all,"E") && targetReadFailure == null)
                submit(trade,pos,all,"E",remaining,desired,true);
            return;
        }
        if (decimal(stop,"sz").compareTo(remaining) != 0 || desired.compareTo(currentStop) != 0) {
            Map<String,String> amend = new LinkedHashMap<>(Map.of("instId",symbol,"posSide",pos.posSide(),"tdMode","isolated",
                    "algoId",required(stop,"algoId"),"newSz",fmt(remaining)));
            if (desired.compareTo(currentStop) != 0) {
                amend.put("newSlTriggerPx",fmt(desired));
                amend.put("newSlOrdPx","-1");
            }
            status(trade,"AWAITING_STOP_AMENDMENT");
            accepted(gateway.amendAlgoOrder(amend, context(trade,TradingOperationType.AMEND_PROTECTION)));
            return;
        }
        trade.setSlPrice(currentStop);
        if (attached != null && separateStop != null) {
            status(trade,"RETIRING_LEGACY_OCO");
            cancel(symbol,attached);
            return;
        }
        if (targetReadFailure != null) throw targetReadFailure;
        if (!terminalOrder(entry)) {
            status(trade,"ENTRY_PARTIALLY_FILLED");
            return;
        }
        if (remaining.add(pFilled).add(qFilled).compareTo(filled) != 0) {
            status(trade,"QUANTITY_RECONCILIATION_PENDING");
            return;
        }
        if (all.stream().anyMatch(l -> !l.terminal && !active.containsKey(l.role))) {
            status(trade,"EXIT_EXECUTION_PENDING");
            return;
        }
        if (target(trade,pos,all,active.get("P"),"P",pSize.subtract(pFilled),trade.getTpPrice(),rules,isLong)) return;
        if (target(trade,pos,all,active.get("Q"),"Q",qSize.subtract(qFilled),trade.getTp2Price(),rules,isLong)) return;
        status(trade,stage == 2 ? "RUNNER_PROTECTED" : pSize.signum() == 0 ? "SMALL_POSITION_TRAILING" : "PROTECTION_CONFIRMED");
    }

    private PositionSummary verifiedPosition(SingleSymbolTradeRecordEntity trade) {
        var all = positions.verifiedPositions();
        var matches = all.stream().filter(p -> isolatedPosition(trade,p)).toList();
        if (matches.size() != 1) throw new IllegalStateException("Ambiguous exchange position");
        var selected = matches.get(0);
        // Local ownership is keyed by instrument/posSide. Never bind an ambiguous isolated/cross pair.
        if (trade.getExitPolicyJson() != null && all.stream().anyMatch(p -> p != selected
                && trade.getSymbol().equalsIgnoreCase(p.instId()) && selected.posSide().equalsIgnoreCase(p.posSide())
                && new BigDecimal(p.size()).signum() != 0))
            throw new IllegalStateException("Ambiguous margin modes for position key");
        return selected;
    }

    private boolean target(SingleSymbolTradeRecordEntity trade, PositionSummary pos, List<SingleSymbolProtectionLeg> all,
            JsonNode working, String role, BigDecimal size, BigDecimal target, OkxInstrumentRules rules, boolean isLong) {
        if (size.compareTo(rules.minSize()) < 0) return false;
        if (working != null) {
            if (decimal(working,"sz").compareTo(size) == 0 && decimal(working,"tpTriggerPx").compareTo(target) == 0)
                return false;
            status(trade,"AWAITING_TARGET_AMENDMENT");
            accepted(gateway.amendAlgoOrder(Map.of("instId",trade.getSymbol(),"posSide",pos.posSide(),"tdMode","isolated",
                    "algoId",required(working,"algoId"),"newSz",fmt(size),
                    "newTpTriggerPx",fmt(target),"newTpOrdPx","-1"),context(trade,TradingOperationType.AMEND_PROTECTION)));
            return true;
        }
        if (outstanding(all,role)) return false;
        status(trade,"AWAITING_TARGET_CONFIRMATION");
        submit(trade,pos,all,role,size,target,crossed(pos.markPrice(),target,isLong));
        return true;
    }

    static boolean crossed(BigDecimal mark, BigDecimal target, boolean rising) {
        return mark != null && mark.signum() > 0 && (rising ? mark.compareTo(target) >= 0 : mark.compareTo(target) <= 0);
    }

    private void submit(SingleSymbolTradeRecordEntity trade, PositionSummary pos, List<SingleSymbolProtectionLeg> all,
            String role, BigDecimal size, BigDecimal price, boolean market) {
        int generation = (int)all.stream().filter(l -> role.equals(l.role)).count() + 1;
        SingleSymbolProtectionLeg leg = new SingleSymbolProtectionLeg(trade.getId(),role,generation);
        leg.market = market;
        legs.saveAndFlush(leg);
        Map<String,String> p = new LinkedHashMap<>(Map.of("instId",trade.getSymbol(),"tdMode","isolated",
                "side",closeSide(trade),"posSide",pos.posSide(),"reduceOnly","true","sz",fmt(size)));
        try {
            if (market) {
                p.put("ordType","market");
                p.put("clOrdId",leg.clientId);
                accepted(gateway.placeOrder(new LinkedHashMap<>(p),context(trade,TradingOperationType.REDUCE_POSITION)));
            } else {
                boolean stop = role.equals("S");
                p.put("ordType","conditional");
                p.put("algoClOrdId",leg.clientId);
                String prefix = stop ? "sl" : "tp";
                p.put(prefix + "TriggerPx",fmt(price));
                p.put(prefix + "TriggerPxType","mark");
                p.put(prefix + "OrdPx","-1");
                accepted(gateway.placeAlgoOrder(p,context(trade,stop ? TradingOperationType.PLACE_STOP_LOSS
                        : TradingOperationType.PLACE_TAKE_PROFIT)));
            }
        } catch (OkxApiRejectedException | OrderNotSubmittedException ex) {
            leg.terminal = true;
            legs.saveAndFlush(leg);
            throw ex;
        }
    }

    private void refresh(SingleSymbolTradeRecordEntity trade, SingleSymbolProtectionLeg leg, List<JsonNode> pending,
            Map<String,JsonNode> active, String posSide) {
        if (leg.market) {
            JsonNode order = row(gateway.queryOrder(Map.of("instId",trade.getSymbol(),"clOrdId",leg.clientId)));
            checkCloseIdentity(trade,order,posSide);
            if (!leg.clientId.equals(value(order,"clOrdId"))) throw new IllegalStateException("Exit identity mismatch");
            if ("E".equals(leg.role)) {
                String state = required(order, "state");
                boolean terminal = terminalOrder(order);
                if (!terminal && !"live".equals(state) && !"partially_filled".equals(state))
                    throw new IllegalStateException("Unknown regular exit state");
                BigDecimal filled = new BigDecimal(required(order, "accFillSz"));
                if (filled.signum() < 0 || "filled".equals(state) && filled.signum() == 0)
                    throw new IllegalStateException("Invalid exit accFillSz");
                update(leg, filled, terminal, state);
            } else {
                update(leg,decimal(order,"accFillSz"),terminalOrder(order));
            }
            return;
        }
        JsonNode algo = pending.stream().filter(a -> leg.clientId.equals(value(a,"algoClOrdId"))).findFirst()
                .orElseGet(() -> row(gateway.queryAlgoOrder(Map.of("algoClOrdId",leg.clientId))));
        checkCloseIdentity(trade,algo,posSide);
        if (!leg.clientId.equals(value(algo,"algoClOrdId"))) throw new IllegalStateException("Algo identity mismatch");
        String state = required(algo,"state");
        if ("live".equals(state)) {
            active.put(leg.role,algo);
            return;
        }
        Set<String> children = childIds(algo);
        if (!children.isEmpty()) {
            BigDecimal filled = BigDecimal.ZERO;
            boolean done = !"partially_effective".equals(state);
            for (String child : children) {
                JsonNode order = row(gateway.queryOrder(Map.of("instId",trade.getSymbol(),"ordId",child)));
                checkCloseIdentity(trade,order,posSide);
                if (!child.equals(value(order,"ordId"))) throw new IllegalStateException("Exit child identity mismatch");
                filled = filled.add(new BigDecimal(required(order,"accFillSz")));
                done &= terminalOrder(order);
            }
            update(leg,filled,done);
        } else if ("canceled".equals(state) || "order_failed".equals(state)) {
            update(leg,leg.confirmedFill,true);
        } else {
            throw new IllegalStateException("Awaiting triggered exit child confirmation");
        }
    }

    static Set<String> childIds(JsonNode algo) {
        Set<String> children = new LinkedHashSet<>();
        String single = value(algo,"ordId");
        if (!single.isBlank()) children.add(single);
        for (JsonNode node : algo.path("ordIdList")) {
            String id = node.isObject() ? required(node,"ordId") : node.asText("");
            if (!id.isBlank()) children.add(id);
        }
        return children;
    }

    private JsonNode attachment(SingleSymbolTradeRecordEntity trade, JsonNode entry, List<JsonNode> pending, String side,
                                boolean recoverLegacyFill) {
        String client = "A" + trade.getEntryClientId();
        JsonNode current = pending.stream().filter(a -> client.equals(value(a,"algoClOrdId"))).findFirst().orElse(null);
        if (current != null) {
            checkCloseIdentity(trade,current,side);
            String id = required(current,"algoId");
            if (!id.equals(trade.getAttachedAlgoId()) || trade.isAttachmentTerminal()) {
                trade.setAttachedAlgoId(id);
                trade.setAttachmentTerminal(false);
                trade.setAttachedExitFill(null);
                records.saveAndFlush(trade);
            }
            if (!"live".equals(value(current,"state"))) throw new IllegalStateException("Attachment is triggering");
            return current;
        }
        // Pre-V72 rows already know the attachment ended, but may lack its executed quantity.
        if (trade.isAttachmentTerminal() && (!recoverLegacyFill || trade.getAttachedExitFill() != null)) return null;
        String id = trade.getAttachedAlgoId();
        if (id == null) {
            for (JsonNode attached : entry.path("attachAlgoOrds")) {
                if (client.equals(value(attached,"attachAlgoClOrdId")) && !value(attached,"attachAlgoId").isBlank()) {
                    id = value(attached,"attachAlgoId");
                    break;
                }
            }
        }
        if (id == null) return null;
        JsonNode detail;
        try {
            detail = row(gateway.queryAlgoOrder(Map.of("algoId",id)));
        } catch (OkxApiRejectedException ex) {
            // A parent may expose an attachment ID before OKX creates the independent order.
            if ((trade.getAttachedAlgoId() == null || trade.isAttachmentTerminal())
                    && ex.getMessage() != null && ex.getMessage().contains("51603"))
                return null;
            throw ex;
        }
        checkCloseIdentity(trade,detail,side);
        if (!id.equals(value(detail,"algoId")) || !client.equals(value(detail,"algoClOrdId")))
            throw new IllegalStateException("Attachment exchange identity mismatch");
        String state = required(detail,"state");
        if ("live".equals(state)) return detail;
        Set<String> children = childIds(detail);
        if (!(Set.of("canceled","order_failed").contains(state) || "effective".equals(state) && !children.isEmpty()))
            throw new IllegalStateException("Awaiting attached order completion");
        BigDecimal attachedFill = BigDecimal.ZERO;
        for (String child : children) {
            JsonNode order = row(gateway.queryOrder(Map.of("instId",trade.getSymbol(),"ordId",child)));
            checkCloseIdentity(trade,order,side);
            if (!child.equals(value(order,"ordId")) || !terminalOrder(order))
                throw new IllegalStateException("Awaiting attached exit child completion");
            BigDecimal quantity = new BigDecimal(required(order,"accFillSz"));
            if (quantity.signum() < 0) throw new IllegalStateException("Invalid attached exit fill");
            attachedFill = attachedFill.add(quantity);
        }
        trade.setAttachedAlgoId(id);
        trade.setAttachedExitFill(attachedFill);
        trade.setAttachmentTerminal(true);
        records.saveAndFlush(trade);
        return null;
    }

    private void update(SingleSymbolProtectionLeg leg, BigDecimal fill, boolean terminal) {
        update(leg, fill, terminal, leg.exchangeState);
    }

    private void update(SingleSymbolProtectionLeg leg, BigDecimal fill, boolean terminal, String state) {
        if (leg.confirmedFill.compareTo(fill) > 0) throw new IllegalStateException("Exit fill regressed");
        if (leg.confirmedFill.compareTo(fill) != 0 || leg.terminal != terminal || !Objects.equals(leg.exchangeState, state)) {
            leg.confirmedFill = fill;
            leg.terminal = terminal;
            leg.exchangeState = state;
            legs.saveAndFlush(leg);
        }
    }

    enum ExitResult { WAITING, STRATEGY_EXIT, EXTERNAL_OR_UNATTRIBUTED }

    /** Called before allowing a new entry, after the engine sees flat. */
    ExitResult retire(TradingAgentEntity agent, String symbol) {
        return retire(agent, symbol, true);
    }

    ExitResult retire(TradingAgentEntity agent, String symbol, boolean cancelWorking) {
        SingleSymbolTradeRecordEntity trade = owned(agent,symbol,!cancelWorking);
        if (positions.verifiedPositions().stream().anyMatch(p -> isolatedPosition(trade,p)))
            return ExitResult.WAITING;
        JsonNode entry = entry(trade);
        if (!terminalOrder(entry)) return ExitResult.WAITING;
        if (!cancelWorking && (!"isolated".equals(value(entry, "tdMode")) || entry.path("reduceOnly").asBoolean(false)
                || !("net".equals(value(entry, "posSide")) || trade.getDirection().equalsIgnoreCase(value(entry, "posSide")))
                || positive(entry, "accFillSz").compareTo(trade.getContractSize()) != 0))
            throw new IllegalStateException("交易所开仓方向、保证金模式或累计成交数量与本地流水不一致");
        List<JsonNode> pending = pending(symbol);
        if (trade.getExitPolicyJson() != null) return ladder.retire(trade, entry, pending, cancelWorking);
        String side = required(entry,"posSide");
        JsonNode attached = attachment(trade,entry,pending,side,true);
        if (attached != null) {
            if (cancelWorking) cancel(symbol,attached);
            return ExitResult.WAITING;
        }
        var exitLegs = legs.findByTradeIdOrderByGenerationAsc(trade.getId());
        for (SingleSymbolProtectionLeg leg : exitLegs) {
            if (leg.terminal && !SingleSymbolSystemExit.unresolvedLegacyClose(leg)) continue;
            Map<String,JsonNode> active = new HashMap<>();
            refresh(trade,leg,pending,active,side);
            if (cancelWorking && active.containsKey(leg.role)) cancel(symbol,active.get(leg.role));
            if (!leg.terminal) return ExitResult.WAITING;
        }
        trade.setConfirmedStopPrice(null);
        status(trade,"RETIRED");
        BigDecimal strategyFill = exitLegs.stream().map(l -> l.confirmedFill)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (trade.getAttachedExitFill() != null) strategyFill = strategyFill.add(trade.getAttachedExitFill());
        return strategyFill.compareTo(positive(entry,"accFillSz")) == 0
                ? ExitResult.STRATEGY_EXIT : ExitResult.EXTERNAL_OR_UNATTRIBUTED;
    }

    private List<JsonNode> pending(String symbol) {
        List<JsonNode> result = new ArrayList<>();
        for (String type : List.of("conditional","oco")) {
            Map<String,String> query = new HashMap<>(Map.of("instId",symbol,"instType","SWAP","ordType",type));
            while (true) {
                JsonNode page = data(gateway.currentAlgoOrders(query));
                page.forEach(result::add);
                if (page.size() < 100) break;
                String cursor = required(page.get(page.size()-1),"algoId");
                if (cursor.equals(query.put("after",cursor))) throw new IllegalStateException("Algo page cursor stalled");
            }
        }
        return result;
    }

    private void cancel(String symbol, JsonNode algo) {
        accepted(gateway.cancelAlgoOrder(Map.of("instId",symbol,"algoId",required(algo,"algoId"))));
    }

    private void status(SingleSymbolTradeRecordEntity trade,String status) {
        trade.setProtectionStatus(status);
        records.saveAndFlush(trade);
    }

    static void checkCloseIdentity(SingleSymbolTradeRecordEntity trade, JsonNode order,String posSide) {
        if (!trade.getSymbol().equals(value(order,"instId")) || !closeSide(trade).equals(value(order,"side"))
                || !posSide.equals(value(order,"posSide")))
            throw new IllegalStateException("Exit instrument or direction mismatch");
    }

    static TradingOperationContext context(SingleSymbolTradeRecordEntity trade,TradingOperationType type) {
        return new TradingOperationContext(type,trade.getUserName(),trade.getOrderId(),null,trade.getDirection());
    }

    static boolean outstanding(List<SingleSymbolProtectionLeg> all,String role) {
        return all.stream().anyMatch(l -> role.equals(l.role) && !l.terminal);
    }
    static BigDecimal total(List<SingleSymbolProtectionLeg> all,String role) {
        return all.stream().filter(l -> role.equals(l.role)).map(l -> l.confirmedFill).reduce(BigDecimal.ZERO,BigDecimal::add);
    }
    private static boolean isolatedPosition(SingleSymbolTradeRecordEntity trade, PositionSummary position) {
        return "isolated".equalsIgnoreCase(position.marginMode())
                && PositionSideMatcher.matches(trade.getSymbol(),trade.getDirection(),null,position);
    }

    static String closeSide(SingleSymbolTradeRecordEntity t) {
        return "long".equalsIgnoreCase(t.getDirection()) ? "sell" : "buy";
    }
    static boolean terminalOrder(JsonNode o) {
        return Set.of("filled","canceled","mmp_canceled").contains(value(o,"state"));
    }
    static void accepted(JsonNode response) {
        JsonNode result = row(response);
        String code = required(result,"sCode");
        if (!"0".equals(code)) throw OkxApiRejectedException.fromResponse(code,"OKX order rejected " + code);
    }
    static JsonNode data(JsonNode res) {
        if (res == null || !"0".equals(value(res,"code")) || !res.path("data").isArray())
            throw new IllegalStateException("OKX readback unavailable");
        return res.path("data");
    }
    static JsonNode row(JsonNode res) {
        JsonNode a = data(res);
        if (a.size() != 1) throw new IllegalStateException("OKX order not uniquely confirmed");
        return a.get(0);
    }
    static String value(JsonNode n,String k) { return n.path(k).asText(""); }
    static String required(JsonNode n,String k) {
        String s = value(n,k);
        if (s.isBlank()) throw new IllegalStateException("Missing OKX field " + k);
        return s;
    }
    static BigDecimal decimal(JsonNode n,String k) {
        String s = value(n,k);
        return s.isBlank() ? BigDecimal.ZERO : new BigDecimal(s);
    }
    static BigDecimal positive(JsonNode n,String k) {
        BigDecimal v = new BigDecimal(required(n,k));
        if (v.signum() <= 0) throw new IllegalStateException("Unconfirmed OKX " + k);
        return v;
    }
    static String fmt(BigDecimal v) { return v.stripTrailingZeros().toPlainString(); }
}

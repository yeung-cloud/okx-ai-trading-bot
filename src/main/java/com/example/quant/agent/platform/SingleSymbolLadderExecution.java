package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.okxtrade.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.example.quant.agent.platform.SingleSymbolProtectionService.*;

/** Versioned fixed-symbol policy. Invoked under the same account lock as entry and manual closure. */
final class SingleSymbolLadderExecution {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolLadderExecution.class);
    private static final MathContext PRECISION = MathContext.DECIMAL128;
    private final SingleSymbolTradeRecordRepository records;
    private final SingleSymbolProtectionLegRepository legs;
    private final OkxOrderGateway gateway;
    SingleSymbolMarkTouches markTouches;

    SingleSymbolLadderExecution(SingleSymbolTradeRecordRepository records, SingleSymbolProtectionLegRepository legs,
            OkxOrderGateway gateway) {
        this.records = records;
        this.legs = legs;
        this.gateway = gateway;
    }

    void reconcile(SingleSymbolTradeRecordEntity trade, PositionSummary position, JsonNode entry,
                   OkxInstrumentRules rules, List<JsonNode> pending, BigDecimal yellowLightStop) {
        var policy = ExitPolicy.fromJson(trade.getExitPolicyJson());
        var book = new SingleSymbolExitOrders(legs, gateway, trade, entry, pending);
        BigDecimal initial = positive(entry,"accFillSz");
        BigDecimal price = positive(entry,"avgPx");
        BigDecimal remaining = new BigDecimal(position.size()).abs();
        boolean isLong = "long".equalsIgnoreCase(trade.getDirection());
        BigDecimal mark = position.markPrice();
        BigDecimal initialStop = trade.getInitialStopPrice();
        if (initialStop == null || initialStop.signum() <= 0) throw new IllegalStateException("Missing initial stop");
        trade.setEntryPrice(price);
        trade.setContractSize(initial);
        boolean validLevels = SingleSymbolRealtimeTradingEngine.applyExchangeFill(trade,rules);
        if (!value(entry,"fee").isBlank() && "USDT".equals(value(entry,"feeCcy")))
            trade.setActualEntryFeeUsdt(SingleSymbolExitOrders.signedUsdtFee(entry).negate());

        String stopRole = book.working.containsKey("S") ? "S" : "A";
        JsonNode stop = book.working.get(stopRole);
        BigDecimal confirmed = stop == null ? null : positive(stop,"slTriggerPx");
        BigDecimal floor = tighter(trade.getSlPrice(),confirmed,isLong);
        trade.setConfirmedStopPrice(confirmed);
        trade.setConfirmedStopSize(stop == null ? null : positive(stop,"sz"));
        if (confirmed != null) trade.setSlPrice(tighter(floor,initialStop,isLong));
        BigDecimal knownClosed = book.legs.stream().map(l -> l.confirmedFill).reduce(BigDecimal.ZERO,BigDecimal::add);
        int quantityComparison = remaining.add(knownClosed).compareTo(initial);

        // A fill through the original stop cannot be repaired by deriving a new risk from that fill.
        if (crossed(price,initialStop,!isLong)) {
            exit(book, remaining, initialStop, "ENTRY_BEYOND_STOP", quantityComparison);
            return;
        }

        if (!validLevels) {
            exit(book,remaining,initialStop,"INVALID_EXIT_LEVELS",quantityComparison);
            return;
        }
        var targets = new ExitLadder.Targets(trade.getTpPrice(),trade.getTp2Price(),trade.getTp3Price());
        var split = ExitLadder.split(initial, policy, rules);
        BigDecimal finalTarget = targets.at(split.single() ? policy.singleTpLevel() : 3);
        boolean finalOrderMissing = !outstanding(book.legs,"T");
        int stage = trade.getProtectionStage();
        BigDecimal favorable = mark;
        if ((stage < 2 || finalOrderMissing) && markTouches != null) {
            // Always consume buffered ticks. Keep slow history reads behind immediate stop work.
            boolean backfill = confirmed != null && remaining.compareTo(trade.getConfirmedStopSize()) == 0
                    && !crossed(mark,confirmed,!isLong)
                    && !crossed(mark,stage == 0 ? targets.tp1() : stage == 1 ? targets.tp2() : finalTarget,isLong);
            favorable = tighter(favorable,markTouches.favorable(trade,entry,isLong,backfill,System.currentTimeMillis()),isLong);
        }
        if (crossed(favorable,targets.tp1(),isLong) || total(book.legs,"P").signum() > 0) stage = Math.max(1,stage);
        if (crossed(favorable,targets.tp2(),isLong) || total(book.legs,"Q").signum() > 0) stage = 2;
        if (stage != trade.getProtectionStage()) {
            log.info("Protection advanced tradeId={} stage={} observedMark={} favorableMark={} maker1Fill={} maker2Fill={}",
                    trade.getId(),stage,mark,favorable,total(book.legs,"P"),total(book.legs,"Q"));
        }
        trade.setProtectionStage(stage);
        BigDecimal desired = tighter(tighter(initialStop, floor, isLong), yellowLightStop, isLong);
        if (stage == 0 && quantityComparison == 0 && favorable != null && trade.getInitialRisk() != null
                && trade.getInitialRisk().signum() > 0 && trade.getInitialNotionalUsdt() != null
                && trade.getInitialNotionalUsdt().signum() > 0) {
            SymbolProfile profile = SymbolProfile.classify(trade.getSymbol(), price, null, null);
            BigDecimal earlyR = effectiveEarlyBreakEvenR(profile, trade.getLeverage(), policy);
            if (earlyR != null && earlyR.signum() > 0 && earlyR.compareTo(policy.tp1R()) < 0) {
                BigDecimal earlyDist = trade.getInitialRisk().multiply(earlyR);
                BigDecimal earlyTrigger = price.add(isLong ? earlyDist : earlyDist.negate(), PRECISION);
                if (crossed(favorable, earlyTrigger, isLong)) {
                    var earlyBreakEven = ExitLadder.breakEven(price, isLong, policy.costFraction(), BigDecimal.ZERO,
                            trade.getInitialNotionalUsdt(), BigDecimal.ONE, rules.tickSize());
                    if (tighter(desired, earlyBreakEven, isLong).compareTo(desired) != 0) {
                        log.info("Early break-even stop armed tradeId={} symbol={} profile={} earlyR={} favorableMark={} newStop={}",
                                trade.getId(), trade.getSymbol(), profile.label(), earlyR, favorable, earlyBreakEven);
                    }
                    desired = tighter(desired, earlyBreakEven, isLong);
                }
            }
        }
        if (stage >= 1 && quantityComparison == 0) {
            BigDecimal realized = realizedNet(trade,book);
            if (realized != null) {
                var breakEven = ExitLadder.breakEven(price,isLong,policy.costFraction(),realized,
                        trade.getInitialNotionalUsdt(),remaining.divide(initial,PRECISION),rules.tickSize());
                desired = tighter(desired,breakEven,isLong);
            }
        }
        BigDecimal lockR = stage == 2 ? policy.stage2LockR() : policy.stage1LockR();
        if (stage >= 1 && lockR.signum() > 0) {
            var lockDistance = trade.getInitialRisk().multiply(lockR);
            var lockPrice = price.add(isLong ? lockDistance : lockDistance.negate());
            var tick = rules.tickSize();
            lockPrice = lockPrice.divide(tick,0,isLong ? java.math.RoundingMode.CEILING
                    : java.math.RoundingMode.FLOOR).multiply(tick);
            desired = tighter(desired,lockPrice,isLong);
        }

        // Once a full-exit trigger has executed, a later mark reversal cannot reactivate the ladder.
        var finalExecution = book.legs.stream().filter(SingleSymbolLadderExecution::finalExit).findFirst();
        if (finalExecution.isPresent()) {
            var trigger = finalExecution.get();
            if (!trigger.terminal && !trigger.executionComplete || book.isExecuting("E")) {
                if (stop != null && quantityComparison <= 0 && positive(stop,"sz").compareTo(remaining) != 0) {
                    status(trade,"AWAITING_STOP_AMENDMENT");
                    book.amend(stopRole,stop,remaining,null);
                } else {
                    status(trade,"EXIT_EXECUTION_PENDING");
                }
                return;
            }
            exit(book, remaining, trigger.referencePrice, "TERMINAL_EXIT_RESIDUAL", quantityComparison);
            return;
        }
        if (finalOrderMissing && crossed(favorable,finalTarget,isLong) && terminalOrder(entry)) {
            status(trade,"EXIT_EXECUTION_PENDING");
            if (quantityComparison <= 0) {
                logSmallDowngrade(book,split,policy,initial,rules);
                book.submit("T","market",remaining,finalTarget,finalTarget,"TERMINAL_TARGET_TOUCHED");
            }
            return;
        }
        if (crossed(mark,desired,!isLong)) {
            exit(book,remaining,desired,stage == 1 ? "BREAK_EVEN_ALREADY_CROSSED" : "STOP_ALREADY_CROSSED",
                    quantityComparison);
            return;
        }
        if (stop == null) {
            status(trade,"AWAITING_STOP_CONFIRMATION");
            if (!outstanding(book.legs,"S") && !outstanding(book.legs,"A"))
                book.submit("S","conditional",remaining,initialStop,desired,null);
            else if (book.readFailure != null) throw book.readFailure;
            return;
        }
        if (quantityComparison > 0) {
            status(trade,"AWAITING_POSITION_UPDATE");
            return;
        }
        if (positive(stop,"sz").compareTo(remaining) != 0 || desired.compareTo(confirmed) != 0) {
            status(trade,"AWAITING_STOP_AMENDMENT");
            book.amend(stopRole,stop,remaining,desired.compareTo(confirmed) == 0 ? null : desired);
            return;
        }
        if (book.working.containsKey("S") && book.working.containsKey("A")) {
            // Attachment may first become visible after an independent fallback stop was placed.
            status(trade,"RETIRING_REDUNDANT_STOP");
            book.cancel(book.legs.stream().filter(l -> l.role.equals("A")).findFirst().orElseThrow(), book.working.get("A"));
            return;
        }
        if (book.readFailure != null) throw book.readFailure;
        if (!terminalOrder(entry)) {
            status(trade,"ENTRY_PARTIALLY_FILLED");
            return;
        }
        if (quantityComparison != 0) {
            status(trade,"QUANTITY_RECONCILIATION_PENDING");
            return;
        }
        // The terminal TP always covers the confirmed live remainder, even if neither maker executed.
        JsonNode terminal = book.working.get("T");
        if (terminal == null) {
            if (outstanding(book.legs,"T")) {
                status(trade,"EXIT_EXECUTION_PENDING");
                return;
            }
            boolean touched = crossed(mark,finalTarget,isLong);
            status(trade,"AWAITING_TARGET_CONFIRMATION");
            logSmallDowngrade(book,split,policy,initial,rules);
            book.submit("T", touched ? "market" : "conditional", remaining, finalTarget, finalTarget,
                    split.single() ? "SMALL_POSITION_SINGLE_TARGET" : null);
            return;
        }
        if (positive(terminal,"sz").compareTo(remaining) != 0) {
            status(trade,"AWAITING_TARGET_AMENDMENT");
            book.amend("T", terminal, remaining, null);
            return;
        }

        if (stage == 1 && knownClosed.signum() > 0 && realizedNet(trade,book) == null) {
            status(trade,trade.getActualEntryFeeUsdt() == null ? "AWAITING_ENTRY_FEE" : "EXIT_FILL_FACTS_PENDING");
            return;
        }

        if (target(book,"P",split.tp1(),targets.tp1(),policy.tp1Type(),mark,isLong,rules,policy)) return;
        if (target(book,"Q",split.tp2(),targets.tp2(),policy.tp2Type(),mark,isLong,rules,policy)) return;
        boolean fallback = book.legs.stream().anyMatch(l -> l.fallbackReason != null && "POST_ONLY_FALLBACK".equals(l.fallbackReason));
        status(trade, fallback ? "POST_ONLY_FALLBACK" : split.single() ? "SINGLE_TARGET_PROTECTED" : "PROTECTION_CONFIRMED");
    }

    private void logSmallDowngrade(SingleSymbolExitOrders book, ExitLadder.Split split, ExitPolicy policy,
                                   BigDecimal initial, OkxInstrumentRules rules) {
        if (split.single() && book.legs.stream().noneMatch(l -> "T".equals(l.role)))
            log.warn("Single target for small position tradeId={} level={} initial={} minSize={} lotSize={}",
                    book.trade.getId(),policy.singleTpLevel(),initial,rules.minSize(),rules.lotSize());
    }

    private boolean target(SingleSymbolExitOrders book, String role, BigDecimal allocated, BigDecimal target,
                           String type, BigDecimal mark, boolean isLong, OkxInstrumentRules rules, ExitPolicy policy) {
        BigDecimal size = allocated.subtract(total(book.legs,role));
        if (size.compareTo(rules.minSize()) < 0 || outstanding(book.legs,role)) return false;
        long attempts = book.legs.stream().filter(l -> role.equals(l.role) && "post_only".equals(l.orderType)).count();
        String fallback = null;
        if ("POST_ONLY".equals(type)) {
            BigDecimal offset = rules.tickSize().multiply(BigDecimal.valueOf(attempts));
            BigDecimal limit = target.add(isLong ? offset : offset.negate());
            if (attempts <= policy.postOnlyMaxRetries() && limit.signum() > 0
                    && offset.compareTo(target.multiply(policy.postOnlyMaxDeviationPct()).movePointLeft(2)) <= 0) {
                status(book.trade,attempts == 0 ? "AWAITING_TARGET_CONFIRMATION" : "RETRYING_POST_ONLY");
                book.submit(role,"post_only",size,target,limit,null);
                return true;
            }
            fallback = "POST_ONLY_FALLBACK";
            if (book.legs.stream().noneMatch(l -> role.equals(l.role) && "POST_ONLY_FALLBACK".equals(l.fallbackReason)))
                log.warn("Post-only fallback tradeId={} role={} attempts={} originalTarget={}",
                    book.trade.getId(),role,attempts,target);
        }
        status(book.trade, fallback == null ? "AWAITING_TARGET_CONFIRMATION" : fallback);
        book.submit(role,crossed(mark,target,isLong) ? "market" : "conditional",size,target,target,fallback);
        return true;
    }

    static boolean finalExit(SingleSymbolProtectionLeg leg) {
        return !SingleSymbolSystemExit.unexecutedClaim(leg) && ("E".equals(leg.role)
                || ("T".equals(leg.role) || SingleSymbolExitOrders.stopRole(leg.role))
                && (leg.market || leg.confirmedFill.signum() > 0 || leg.childOrderIds != null
                || "effective".equals(leg.exchangeState) || "order_failed".equals(leg.exchangeState)));
    }

    private void exit(SingleSymbolExitOrders book, BigDecimal size, BigDecimal reference, String reason,
                      int quantityComparison) {
        status(book.trade,"EXIT_EXECUTION_PENDING");
        if (book.isExecuting("E") || quantityComparison > 0) return;
        // A rejected market close can be caused by reserved maker quantities. Release only owned
        // working makers, keep the stop live, and reconcile final fills before resubmission.
        if (book.legs.stream().anyMatch(l -> "E".equals(l.role) && "rejected".equals(l.exchangeState)
                && !SingleSymbolSystemExit.unexecutedClaim(l))) {
            for (var maker : book.legs) {
                if (!maker.terminal && "post_only".equals(maker.orderType)) {
                    JsonNode working = book.working.get(maker.role);
                    if (working != null) book.cancel(maker,working);
                    return;
                }
            }
        }
        book.submit("E","market",size,reference,reference,reason);
    }

    private static BigDecimal realizedNet(SingleSymbolTradeRecordEntity trade, SingleSymbolExitOrders book) {
        BigDecimal net = BigDecimal.ZERO;
        for (var leg : book.legs) {
            if (leg.confirmedFill.signum() == 0) continue;
            BigDecimal actual = SingleSymbolExitAudit.realizedNetUsdt(trade,leg);
            if (actual == null) return null;
            net = net.add(actual);
        }
        return net;
    }

    SingleSymbolProtectionService.ExitResult retire(SingleSymbolTradeRecordEntity trade, JsonNode entry,
                                                    List<JsonNode> pending) {
        return retire(trade, entry, pending, true);
    }

    SingleSymbolProtectionService.ExitResult retire(SingleSymbolTradeRecordEntity trade, JsonNode entry,
                                                    List<JsonNode> pending, boolean cancelWorking) {
        var book = new SingleSymbolExitOrders(legs,gateway,trade,entry,pending);
        boolean waiting = false;
        for (var leg : book.legs) {
            if (leg.terminal) continue;
            waiting = true;
            var order = book.working.get(leg.role);
            if (cancelWorking && order != null && !leg.market) book.cancel(leg,order);
        }
        if (book.readFailure != null) throw book.readFailure;
        if (waiting) {
            status(trade,"RETIRING_EXIT_ORDERS");
            return ExitResult.WAITING;
        }
        trade.setConfirmedStopPrice(null);
        trade.setConfirmedStopSize(null);
        trade.setAttachmentTerminal(true);
        if (markTouches != null) markTouches.clear(trade.getId());
        trade.setAttachedExitFill(total(book.legs,"A"));
        status(trade,"RETIRED");
        var filled = book.legs.stream().map(l -> l.confirmedFill).reduce(BigDecimal.ZERO,BigDecimal::add);
        return filled.compareTo(positive(entry,"accFillSz")) == 0 ? ExitResult.STRATEGY_EXIT
                : ExitResult.EXTERNAL_OR_UNATTRIBUTED;
    }

    static BigDecimal effectiveEarlyBreakEvenR(SymbolProfile profile, Integer leverage, ExitPolicy policy) {
        if (leverage == null || leverage < 25) return profile.earlyBreakEvenR();
        BigDecimal risk = policy.effectiveRiskFraction();
        BigDecimal costFloor = policy.costFraction().multiply(new BigDecimal("1.10"));
        BigDecimal roeMove = new BigDecimal("0.225").divide(BigDecimal.valueOf(leverage), PRECISION);
        BigDecimal early = roeMove.max(costFloor).divide(risk, PRECISION).max(new BigDecimal("0.50"));
        return early.compareTo(policy.tp1R()) < 0 ? early : null;
    }

    static BigDecimal tighter(BigDecimal a, BigDecimal b, boolean isLong) {
        if (a == null) return b;
        if (b == null) return a;
        return isLong ? a.max(b) : a.min(b);
    }

    private void status(SingleSymbolTradeRecordEntity trade, String value) {
        trade.setProtectionStatus(value);
        records.saveAndFlush(trade);
    }
}

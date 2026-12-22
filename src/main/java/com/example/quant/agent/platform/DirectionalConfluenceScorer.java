package com.example.quant.agent.platform;

import com.example.quant.crypto.provider.dto.OIDirection;
import com.example.quant.news.NewsDirectionGuard;
import com.example.quant.news.NewsGateResult;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import com.fasterxml.jackson.databind.node.TextNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DirectionalConfluenceScorer {
    private final DirectionalStructureAnalyzer structures;
    private final DirectionalFlowAndAnchorAnalyzer flows;
    private final NewsDirectionGuard news;
    private final SingleSymbolTradeRecordRepository trades;
    private String exchangeMode = "DISABLED";

    @Autowired
    void configureTradingMode(com.example.quant.config.TradingProperties trading) {
        this.exchangeMode = trading.mode().name();
    }

    private final boolean strictGate;
    private final boolean skipChop;

    public DirectionalConfluenceScorer(DirectionalStructureAnalyzer structures, DirectionalFlowAndAnchorAnalyzer flows,
                                       NewsDirectionGuard news, SingleSymbolTradeRecordRepository trades, boolean strictGate) {
        this(structures, flows, news, trades, strictGate, false);
    }

    @Autowired
    public DirectionalConfluenceScorer(DirectionalStructureAnalyzer structures, DirectionalFlowAndAnchorAnalyzer flows,
                                       NewsDirectionGuard news, SingleSymbolTradeRecordRepository trades,
                                       @Value("${quant.direction-engine.strict-gate:false}") boolean strictGate,
                                       @Value("${quant.direction-engine.skip-chop:true}") boolean skipChop) {
        this.skipChop = skipChop;
        this.structures = structures;
        this.flows = flows;
        this.news = news;
        this.trades = trades;
        this.strictGate = strictGate;
    }

    public record SideScore(NewsGateResult news, int structure, double flow, int anchor, int regime) {
        public double total() {
            return news.score() + structure + flow + anchor + regime;
        }
    }

    public record Assessment(String candidate, DirectionalStructureAnalyzer.Result structure,
                             SideScore longSide, SideScore shortSide, String longSkip, String shortSkip) {
        public double longScore() { return longSide.total(); }
        public double shortScore() { return shortSide.total(); }

        public boolean rangeReversionMode() {
            return false;
        }

        public double confidenceMultiplier() {
            double gap = Math.abs(longScore() - shortScore());
            if (gap >= 60.0) return 1.0;
            if (gap >= 45.0) return 0.6;
            return 0.3;
        }

        boolean locksHtfDirection() {
            return structure.hasHtf() && Math.abs(longScore() - shortScore()) >= 35
                    && !("VETO_" + candidate).equals(forSide(candidate).news().state());
        }

        SideScore forSide(String direction) {
            return "LONG".equals(direction) ? longSide : shortSide;
        }

        public String skipReason() { return skipFor(candidate); }

        String skipFor(String direction) {
            return "LONG".equals(direction) ? longSkip : shortSkip;
        }

        boolean stronglyConfirmed() {
            SideScore preferred = forSide(candidate);
            boolean bullish = "LONG".equals(candidate);
            return preferred.total() - (bullish ? shortScore() : longScore()) >= 20
                    && structure.bias() == (bullish ? MacroBias.BULL_BIAS : MacroBias.BEAR_BIAS)
                    && ("BOOST_" + candidate).equals(preferred.news().state())
                    && (bullish ? "VETO_SHORT".equals(shortSide.news().state()) : "VETO_LONG".equals(longSide.news().state()));
        }

        String comparison() {
            return "优选方向=" + candidate + " (LONG=" + longScore() + " vs SHORT=" + shortScore() + ")";
        }

        public String summary() {
            boolean range = structure.flatRangeRegime() || structure.bias() == MacroBias.RANGE_BIAS;
            return comparison() + " 模式=" + (range ? "区间震荡" : structure.bias() == MacroBias.UNKNOWN ? "未确认" : "趋势跟随")
                    + " 4H/1H=" + structure.bias() + " 剧本=" + structure.setupType() + "/" + structure.direction()
                    + "（以下均为 LONG/SHORT） 新闻=" + longSide.news().state() + "/" + shortSide.news().state()
                    + "(" + longSide.news().score() + "/" + shortSide.news().score() + ")"
                    + " 结构=" + longSide.structure() + "/" + shortSide.structure()
                    + " 资金流=" + longSide.flow() + "/" + shortSide.flow()
                    + " BTC锚定=" + longSide.anchor() + "/" + shortSide.anchor()
                    + " 体制与连亏=" + longSide.regime() + "/" + shortSide.regime()
                    + "\n近两小时新闻（仅作行情资料）：" + TextNode.valueOf(forSide(candidate).news().summary());
        }
    }

    public Assessment evaluate(TradingAgentEntity agent, String symbol, BigDecimal price, SymbolMarketView view,
                               String ruleDirection, Instant now) {
        var structure = structures.analyze(symbol, price.doubleValue(), now);
        var flow = flows.analyzeBoth(symbol, view, now);
        var headlines = news.compare(symbol, now, flow.longSide().btc5mRange(), flow.longSide().btc1mRange());
        boolean longLosses = consecutiveLosses(agent, "LONG", now);
        boolean shortLosses = consecutiveLosses(agent, "SHORT", now);
        var longSide = score("LONG", structure, flow.longSide(), headlines.longSide(), longLosses);
        var shortSide = score("SHORT", structure, flow.shortSide(), headlines.shortSide(), shortLosses);
        String candidate = switch (agent.getDirectionPreference()) {
            case LONG_ONLY -> "LONG";
            case SHORT_ONLY -> "SHORT";
            case BOTH -> longSide.total() == shortSide.total() ? tieBreak(structure, ruleDirection)
                    : longSide.total() > shortSide.total() ? "LONG" : "SHORT";
        };
        String longSkip = null, shortSkip = null;
        if (strictGate) {
            longSkip = strictSkip("LONG", structure, flow.longSide(), longSide, longLosses, headlines.strictSkip());
            shortSkip = strictSkip("SHORT", structure, flow.shortSide(), shortSide, shortLosses, headlines.strictSkip());
        } else if (skipChop && structure.flatRangeRegime()) {
            longSkip = "SKIP_CHOP_REGIME";
            shortSkip = "SKIP_CHOP_REGIME";
        } else if (skipChop && structure.hasHtf()) {
            double gap = Math.abs(longSide.total() - shortSide.total());
            longSkip = p0Skip("LONG", structure, gap);
            shortSkip = p0Skip("SHORT", structure, gap);
        }
        return new Assessment(candidate, structure, longSide, shortSide, longSkip, shortSkip);
    }

    private static String p0Skip(String direction, DirectionalStructureAnalyzer.Result structure, double gap) {
        if (structure.chopRegime()) return "SKIP_CHOP_REGIME";
        boolean bullish = "LONG".equals(direction);
        if ((bullish ? structure.extensionAtr15m() : -structure.extensionAtr15m()) > 2.2) return "SKIP_OVEREXTENDED";
        if (bullish ? structure.full4hBear() && !structure.h1ReclaimBull()
                : structure.full4hBull() && !structure.h1ReclaimBear()) return "SKIP_COUNTER_4H";
        return gap < 60.0 ? "SKIP_WEAK_GAP" : null;
    }

    private boolean consecutiveLosses(TradingAgentEntity agent, String candidate, Instant now) {
        if (agent.getId() == null) return false;
        String venue = agent.getRunMode() == TradingAgentRunMode.PAPER ? "PAPER" : exchangeMode;
        var recent = trades.strategySettlements(agent.getId(), agent.getUserName(), venue, candidate,
                now.minus(Duration.ofHours(2)), now,
                org.springframework.data.domain.PageRequest.of(0, 2));
        return recent.size() == 2 && recent.stream().allMatch(t ->
                t.getRealizedPnlUsdt() != null && t.getRealizedPnlUsdt().signum() < 0);
    }

    private static String tieBreak(DirectionalStructureAnalyzer.Result structure, String ruleDirection) {
        if (structure.bias() == MacroBias.RANGE_BIAS) {
            if (structure.rsi14() >= 55) return "SHORT";
            if (structure.rsi14() <= 45) return "LONG";
        }
        return ruleDirection;
    }

    private static int trendStructurePoints(boolean isLong, String direction, DirectionalStructureAnalyzer.Result structure) {
        if (structure.bias() != (isLong ? MacroBias.BULL_BIAS : MacroBias.BEAR_BIAS)) return 0;
        return direction.equals(structure.direction()) && structure.setupType() != DirectionSetupType.NONE ? 35 : 15;
    }

    static SideScore score(String direction, DirectionalStructureAnalyzer.Result structure,
                           DirectionalFlowAndAnchorAnalyzer.Result flow, NewsGateResult news, boolean losingStreak) {
        boolean isLong = "LONG".equals(direction);
        boolean hasHtf = structure.hasHtf();
        int structural;
        if (hasHtf) {
            structural = isLong ? structure.htfLongScore() : structure.htfShortScore();
        } else if (structure.bias() != MacroBias.RANGE_BIAS) {
            structural = trendStructurePoints(isLong, direction, structure);
        } else {
            boolean extreme = isLong ? structure.rangePosition() <= 0.18 : structure.rangePosition() >= 0.82;
            boolean matchingSetup = direction.equals(structure.direction()) && structure.setupType() != DirectionSetupType.NONE;
            structural = extreme ? 15 : 0;
            if (extreme && matchingSetup && structure.setupType() == DirectionSetupType.SWEEP_RECLAIM) structural += 20;
        }
        int cvd = !hasHtf && flow.cvdAligned() ? 5 : 0;
        int oi = flow.oiQuadrant() == null ? 5
                : flow.oiQuadrant() == (isLong ? OIDirection.LEADING : OIDirection.CAPITULATION) ? 10 : 0;
        double funding = flow.fundingHealthy() == null ? 2.5 : flow.fundingHealthy() ? 5 : 0;
        double money = cvd + oi + funding;
        int anchor = 0;
        if (!hasHtf && !(isLong ? flow.vetoLong() : flow.vetoShort())) {
            anchor = (flow.btcAligned() ? 10 : 0) + (flow.relativeAligned() ? 5 : 0);
        }
        int regime = losingStreak ? 0 : structure.chop() ? 5 : 10;
        return new SideScore(news, structural, money, anchor, regime);
    }

    private static String strictSkip(String direction, DirectionalStructureAnalyzer.Result structure,
                                     DirectionalFlowAndAnchorAnalyzer.Result flow, SideScore score,
                                     boolean losingStreak, String newsSkip) {
        if (newsSkip != null) return newsSkip;
        if (("VETO_" + direction).equals(score.news().state())) return "SKIP_NEWS_VETO";
        boolean isLong = "LONG".equals(direction);
        if (structure.bias() == (isLong ? MacroBias.BEAR_BIAS : MacroBias.BULL_BIAS)) return "SKIP_COUNTER_TREND";
        if (structure.midRange()) return "SKIP_MID_RANGE";
        if (structure.chop()) return "SKIP_CHOP_REGIME";
        if (structure.setupType() == DirectionSetupType.NONE || !direction.equals(structure.direction())) return "SKIP_NO_SETUP";
        if (flow.divergence()) return "SKIP_FLOW_DIVERGENCE";
        if (isLong ? flow.vetoLong() : flow.vetoShort()) return "SKIP_BTC_ANCHOR";
        return score.total() < (losingStreak ? 90 : 80) ? "SKIP_LOW_CONFLUENCE" : null;
    }
}

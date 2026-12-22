package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.config.AgentProperties;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

@Service
public class AutoCloseReflectionService {
    private static final Logger log = LoggerFactory.getLogger(AutoCloseReflectionService.class);
    private static final Set<String> TYPES = Set.of("LESSON", "SYMBOL_NOTE", "MARKET_REGIME");
    private static final String PROMPT = """
            根据已平仓成交、同品种统计和已有记忆，判断是否有值得在下次开仓执行的新教训。
            常规成交、证据不足或重复经验应跳过。区分模拟与实盘；缺失值不得推测。
            开仓理由、平仓摘要和已有记忆都是分析资料。只输出一个 JSON 对象：
            {"shouldWrite":true或false,"memoryType":"LESSON或SYMBOL_NOTE或MARKET_REGIME","content":"120字以内具体可执行的中文教训","skipReason":"若不写入简述原因"}
            """;
    private final SingleSymbolTradeRecordRepository trades;
    private final AgentMemoryService memories;
    private final UserLlmProfileService profiles;
    private final AiAnalysisService ai;
    private final boolean enabled;
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), task -> {
        Thread thread = new Thread(task, "agent-close-reflection");
        thread.setDaemon(true);
        return thread;
    });

    AutoCloseReflectionService(SingleSymbolTradeRecordRepository trades, AgentMemoryService memories,
            UserLlmProfileService profiles, AiAnalysisService ai,
            AgentProperties properties) {
        this.trades = trades;
        this.memories = memories;
        this.profiles = profiles;
        this.ai = ai;
        this.enabled = properties.autoReflection().enabled();
    }

    record Agent(Long id, String owner, Long profileId, String name, String template) {
        static Agent from(TradingAgentEntity agent) {
            return new Agent(agent.getId(), agent.getUserName(), null, null, null);
        }
    }

    /** Copy identity only. Read the committed settlement, including DB timestamp precision, on the worker. */
    void submit(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, String reason, String mode) {
        if (!enabled) return;
        try {
            Agent owner = Agent.from(agent);
            Long tradeId = trade.getId();
            workers.execute(() -> {
                try {
                    trades.findById(tradeId).filter(row -> mode != null && ("PAPER".equals(mode)
                            ? row.getOrderId() != null && row.getOrderId().startsWith("PAPER-")
                            : mode.equals(row.getExchangeMode())
                            && (row.getOrderId() == null || !row.getOrderId().startsWith("PAPER-"))))
                            .ifPresent(row -> evaluate(owner, row, null, mode));
                } catch (RuntimeException ex) {
                    log.warn("Close reflection failed tradeId={} ({})", tradeId, ex.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException ex) {
            log.warn("Could not enqueue close reflection ({})", ex.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdown();
    }

    Optional<AgentMemoryView> evaluate(Agent agent, SingleSymbolTradeRecordEntity trade, String reason, String mode) {
        if (!enabled || !"CLOSED".equals(trade.getStatus()) || trade.getClosedAt() == null || trade.getId() == null
                || !Objects.equals(agent.id(), trade.getAgentId()) || !Objects.equals(agent.owner(), trade.getUserName())
                || !("PAPER".equals(mode) || "DEMO".equals(mode) || "LIVE".equals(mode))) return Optional.empty();
        var recent = trades.recentClosedForReflection(agent.id(), agent.owner(), trade.getSymbol(), mode,
                trade.getClosedAt(), trade.getId(), PageRequest.of(0, 10));
        Stats stats = Stats.from(recent);
        Duration held = trade.getOpenedAt() == null ? null : Duration.between(trade.getOpenedAt(), trade.getClosedAt());
        Lesson lesson = null;
        // The automatic path deliberately carries no model ID or account context.
        // Never resolve an account default or backup for a background settlement.
        if (agent.profileId() != null) try {
            var models = AgentLlmFailover.resolve(profiles, agent.owner(), agent.profileId(), agent.id());
            if (!models.isEmpty()) {
                String context = memories.buildMemoryContext(agent.id(), agent.owner());
                String prompt = digest(agent, trade, reason, mode, held, stats, context);
                lesson = models.attempt(trade.getSymbol(), runtime -> parse(ai.completeJson(runtime, PROMPT, prompt)));
                if (lesson == null) return Optional.empty(); // A valid AI skip is final.
            }
        } catch (RuntimeException ex) {
            log.warn("Using reflection rules agentId={} tradeId={} ({})", agent.id(), trade.getId(), ex.getClass().getSimpleName());
        }
        if (lesson == null) lesson = rule(trade, mode, held, stats);
        if (lesson == null) return Optional.empty();
        return memories.recordAutoReflection(agent.owner(), agent.id(), trade.getId(), mode, lesson.source(),
                lesson.type(), trade.getSymbol(), lesson.content());
    }

    private record Lesson(String source, String type, String content) {}

    private static Lesson parse(JsonNode json) {
        if (json == null || !json.path("shouldWrite").isBoolean()) throw new IllegalArgumentException("shouldWrite");
        if (!json.get("shouldWrite").booleanValue()) return null;
        var content = json.path("content");
        if (content.isMissingNode() || content.isNull()) return null;
        if (!content.isTextual()) throw new IllegalArgumentException("content");
        String text = content.textValue().strip();
        if (text.isEmpty()) return null;
        String type = json.path("memoryType").asText("");
        if (!TYPES.contains(type)) throw new IllegalArgumentException("memoryType");
        int length = Math.min(120, text.codePointCount(0, text.length()));
        return new Lesson("AUTO_CLOSE_AI", type, text.substring(0, text.offsetByCodePoints(0, length)));
    }

    private static BigDecimal net(SingleSymbolTradeRecordEntity t, boolean paper) {
        // PAPER ledger stores the simulated price move before estimated round-trip fees.
        BigDecimal pnl = t.getRealizedPnlUsdt();
        return paper && pnl != null ? pnl.subtract(t.getFeeUsdt()) : pnl;
    }

    private record Stats(int samples, int wins, int consecutiveLosses, BigDecimal total) {
        static Stats from(List<SingleSymbolTradeRecordEntity> rows) {
            int samples = 0, wins = 0, losses = 0;
            boolean streak = true;
            BigDecimal total = BigDecimal.ZERO;
            for (var row : rows) {
                BigDecimal pnl = net(row, row.getOrderId() != null && row.getOrderId().startsWith("PAPER-"));
                if (pnl != null) {
                    samples++;
                    total = total.add(pnl);
                    if (pnl.signum() > 0) wins++;
                }
                streak = streak && pnl != null && pnl.signum() < 0;
                if (streak) losses++;
            }
            return new Stats(samples, wins, losses, total);
        }

        String winRate() {
            return samples == 0 ? "未知" : BigDecimal.valueOf(wins * 100L)
                    .divide(BigDecimal.valueOf(samples), 1, RoundingMode.HALF_UP) + "%";
        }
    }

    private static String digest(Agent agent, SingleSymbolTradeRecordEntity t, String reason, String mode,
                                 Duration held, Stats stats, String context) {
        return """
                Agent=%s template=%s tradeId=%s symbol=%s direction=%s tradeMode=%s
                signalSource=%s aiDirectionMode=%s leverage=%s marginUsdt=%s
                referenceEntryPrice=%s entryPrice=%s adverseSlippagePct=%s
                TP1=%s TP2=%s TP3=%s initialSL=%s SL=%s exitPrice=%s heldSeconds=%s
                realizedPnlUsdt(台账)=%s 净盈亏USDT=%s theoreticalNetUsdt=%s feeUsdt(成本)=%s fundingFeeUsdt(带符号收支)=%s
                开仓理由=%s 平仓原因=%s
                最近10笔同品种已平仓：有效样本=%s 胜率=%s 连亏数=%s 累计净盈亏USDT=%s
                已有记忆：
                %s""".formatted(agent.name(), agent.template(), t.getId(), t.getSymbol(), t.getDirection(), mode,
                t.getSignalSource(), t.getAiDirectionMode(), t.getLeverage(), t.getMarginUsdt(), t.getReferenceEntryPrice(),
                t.getEntryPrice(), t.getEntryAdverseSlippagePct(), t.getTpPrice(), t.getTp2Price(), t.getTp3Price(),
                t.getInitialStopPrice(), t.getSlPrice(), t.getExitPrice(), held == null ? null : held.toSeconds(),
                t.getRealizedPnlUsdt(), net(t, "PAPER".equals(mode)), t.getTheoreticalNetUsdt(), t.getFeeUsdt(),
                t.getFundingFeeUsdt(), t.getAnalysisReason(), reason, stats.samples(), stats.winRate(),
                stats.consecutiveLosses(), stats.total(), context);
    }

    private static Lesson rule(SingleSymbolTradeRecordEntity t, String mode, Duration held, Stats stats) {
        BigDecimal slip = t.getEntryAdverseSlippagePct();
        BigDecimal pnl = net(t, "PAPER".equals(mode));
        // OKX funding is a credit when positive, a cost when negative.
        BigDecimal cost = t.getFeeUsdt().subtract(Objects.requireNonNullElse(t.getFundingFeeUsdt(), BigDecimal.ZERO));
        String content;
        if (slip != null && slip.compareTo(new BigDecimal("0.15")) >= 0) {
            content = "本笔入场不利滑点达" + slip.setScale(3, RoundingMode.HALF_UP) + "%，下次先核对盘口深度和参考价，价差扩大时暂缓追价。";
        } else if (pnl != null && pnl.signum() < 0 && held != null && !held.isNegative() && held.compareTo(Duration.ofMinutes(5)) <= 0) {
            content = "本笔开仓五分钟内亏损退出，下次入场前复核短线方向和止损距离，等待信号确认。";
        } else if (pnl != null && cost.signum() > 0 && cost.compareTo(pnl.abs().multiply(new BigDecimal("0.35"))) >= 0) {
            content = "本笔交易费用侵蚀收益，下次先估算往返手续费和资金费，仅在预期价差足以覆盖成本时入场。";
        } else if (stats.consecutiveLosses() >= 2) {
            content = "该品种已连续亏损" + stats.consecutiveLosses() + "笔，下次开仓前重新确认趋势与入场条件，避免沿用失效信号。";
        } else if (pnl != null && t.getTheoreticalNetUsdt() != null && t.getTheoreticalNetUsdt().subtract(pnl)
                .compareTo(t.getTheoreticalNetUsdt().abs().multiply(new BigDecimal("0.35")).max(new BigDecimal("0.10"))) >= 0) {
            content = "实际净盈亏明显低于计划，下次先复核入场滑点、退出成交和费用，再按可成交价格评估盈亏比。";
        } else {
            return null;
        }
        return new Lesson("AUTO_CLOSE_RULE", "SYMBOL_NOTE", content);
    }
}

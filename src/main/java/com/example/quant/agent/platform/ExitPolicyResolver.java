package com.example.quant.agent.platform;

import com.example.quant.agent.exit.NetProfitExitPolicy;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.SingleSymbolProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class ExitPolicyResolver {
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final BigDecimal AUTO_STOP_FLOOR_PCT = new BigDecimal("1.50");
    static final List<String> STRATEGY_FIELDS = List.of("rPct", "tp1R", "tp2R", "tp3R", "tp1Pct", "tp2Pct",
            "stage1LockR", "stage2LockR");
    private static final Map<String, String> DEFAULTS = Map.ofEntries(
            Map.entry("rPct", "1.00"), Map.entry("tp1R", "1.5"), Map.entry("tp2R", "2.5"), Map.entry("tp3R", "4.0"),
            Map.entry("tp1Pct", "30"), Map.entry("tp2Pct", "35"), Map.entry("feePct", "0.05"),
            Map.entry("stage1LockR", "0"), Map.entry("stage2LockR", "1.0"),
            Map.entry("slipPct", "0.05"), Map.entry("liquidationBufferPct", "0.10"), Map.entry("singleTpLevel", "3"),
            Map.entry("postOnlyMaxRetries", "2"), Map.entry("postOnlyMaxDeviationPct", "0.05"),
            Map.entry("tp1Type", "POST_ONLY"), Map.entry("tp2Type", "POST_ONLY"),
            Map.entry("tp3Type", "MARK_MARKET"), Map.entry("stopType", "MARK_MARKET"));

    private final SingleSymbolProperties properties;
    private final NetProfitExitPolicy fees;

    public ExitPolicyResolver() { this(new SingleSymbolProperties(), null); }

    @Autowired
    public ExitPolicyResolver(SingleSymbolProperties properties, NetProfitExitPolicy fees) {
        this.properties = properties;
        this.fees = fees;
    }

    public record Resolved(ExitPolicy policy, Map<String, String> sources) {}

    record EntryPolicy(ExitPolicy policy, String reason) {}

    /** 只读取已解析的策略、成本和手填值。没有模型建议时也能冻结完整的交易参数。 */
    static EntryPolicy forProgramTrade(TradingAgentEntity agent, ExitPolicy configured) {
        if (configured == null) return new EntryPolicy(null, "缺少可验证的退出策略");
        var manual = overrides(agent);
        ObjectNode values = ExitPolicy.JSON.valueToTree(configured);
        for (String field : STRATEGY_FIELDS) {
            if (manual.containsKey(field)) values.put(field, manual.get(field));
        }
        try {
            // 单独手填的大比例不能被继承值覆盖。超出剩余额度时，两档未指定的目标等分余量。
            BigDecimal first = new BigDecimal(values.path("tp1Pct").asText());
            BigDecimal second = new BigDecimal(values.path("tp2Pct").asText());
            if (first.add(second).compareTo(BigDecimal.valueOf(100)) >= 0) {
                if (!manual.containsKey("tp2Pct")) values.put("tp2Pct", BigDecimal.valueOf(100).subtract(first).divide(BigDecimal.valueOf(2)));
                else if (!manual.containsKey("tp1Pct")) values.put("tp1Pct", BigDecimal.valueOf(100).subtract(second).divide(BigDecimal.valueOf(2)));
            }
            ExitPolicy policy = ExitPolicy.JSON.treeToValue(values, ExitPolicy.class);
            if (!manual.containsKey("rPct")) {
                if (policy.rPct().compareTo(new BigDecimal("4.5")) > 0) throw new IllegalArgumentException("risk");
                policy = policy.withRiskPct(policy.rPct().max(AUTO_STOP_FLOOR_PCT));
            }
            for (String field : List.of("tp1R", "tp2R", "tp3R")) {
                if (!manual.containsKey(field) && new BigDecimal(values.path(field).asText()).compareTo(BigDecimal.TEN) > 0)
                    throw new IllegalArgumentException("target");
            }
            validateStopTargets(policy);
            return new EntryPolicy(policy, "按手填参数与程序规则冻结止盈止损");
        } catch (IllegalArgumentException | JsonProcessingException invalid) {
            return new EntryPolicy(null, "止盈止损手填值与程序参数冲突，跳过开仓");
        }
    }

    /** 历史模型方案只能用于离线复核。交易引擎使用 forProgramTrade。 */
    @Deprecated
    static EntryPolicy forTrade(TradingAgentEntity agent, ExitPolicy configured, JsonNode proposal) {
        var overrides = overrides(agent);
        var missing = STRATEGY_FIELDS.stream().filter(field -> !overrides.containsKey(field)).toList();
        ObjectNode values = ExitPolicy.JSON.valueToTree(configured);
        for (String field : STRATEGY_FIELDS) {
            if (overrides.containsKey(field)) values.put(field, overrides.get(field));
        }
        for (String field : missing) {
            String value = proposal == null ? "" : proposal.path(field).asText("");
            if (!value.matches("[0-9]{1,4}(\\.[0-9]{1,12})?"))
                return new EntryPolicy(null, "AI 止盈止损方案缺少有效的 " + field + "，本轮跳过开仓");
            values.put(field, value);
        }
        try {
            var policy = ExitPolicy.JSON.treeToValue(values, ExitPolicy.class);
            if (missing.contains("rPct")) {
                if (policy.rPct().compareTo(new BigDecimal("0.3")) < 0 || policy.rPct().compareTo(new BigDecimal("4.5")) > 0)
                    throw new IllegalArgumentException("AI risk outside supported range");
                // Enforce the floor even when no 15m candles are available for ATR adaptation.
                policy = policy.withRiskPct(policy.rPct().max(AUTO_STOP_FLOOR_PCT));
            }
            for (String target : List.of("tp1R", "tp2R", "tp3R")) {
                if (missing.contains(target) && new BigDecimal(values.path(target).asText()).compareTo(BigDecimal.TEN) > 0)
                    throw new IllegalArgumentException("AI target exceeds 10R");
            }
            validateStopTargets(policy);
            if (missing.isEmpty()) return new EntryPolicy(policy, "止盈止损使用 Agent 手动方案");
            return new EntryPolicy(policy, "止盈止损由 AI 补全 " + String.join("、", missing));
        } catch (IllegalArgumentException | JsonProcessingException ex) {
            return new EntryPolicy(null, "AI 止盈止损方案与手填值合并后未通过校验，本轮跳过开仓");
        }
    }

    static ExitPolicy adaptVolatilityStop(TradingAgentEntity agent, ExitPolicy policy, double atr15mPct) {
        if (policy == null || !Double.isFinite(atr15mPct) || atr15mPct <= 0) return policy;
        if (overrides(agent).containsKey("rPct")) return policy;
        double pct = Math.max(AUTO_STOP_FLOOR_PCT.doubleValue(), Math.min(4.5, 2.5 * atr15mPct * 100.0));
        BigDecimal atrStop = BigDecimal.valueOf(pct).setScale(2, RoundingMode.HALF_UP);
        return atrStop.compareTo(policy.rPct()) > 0 ? policy.withRiskPct(atrStop) : policy;
    }

    static ExitPolicy adaptRangeReversionTargets(TradingAgentEntity agent, ExitPolicy policy, boolean rangeMode) {
        if (!rangeMode || policy == null) return policy;
        var manual = overrides(agent);
        ExitPolicy adapted = policy.withLadder(
                manual.containsKey("tp1R") ? policy.tp1R() : new BigDecimal("0.9"),
                manual.containsKey("tp2R") ? policy.tp2R() : new BigDecimal("1.5"),
                manual.containsKey("tp3R") ? policy.tp3R() : new BigDecimal("1.8"),
                manual.containsKey("tp1Pct") ? policy.tp1Pct() : BigDecimal.valueOf(50),
                manual.containsKey("tp2Pct") ? policy.tp2Pct() : BigDecimal.valueOf(40),
                policy.stage1LockR(), manual.containsKey("stage2LockR") ? policy.stage2LockR() : new BigDecimal("0.50"));
        validateStopTargets(adapted);
        return adapted;
    }

    private static BigDecimal roeCapR(int roePercent, int leverage, BigDecimal risk) {
        return BigDecimal.valueOf(roePercent, 2).divide(risk.multiply(BigDecimal.valueOf(leverage)),
                MathContext.DECIMAL128);
    }

    static ExitPolicy calibrate(TradingAgentEntity agent, ExitPolicy policy, int leverage) {
        if (leverage < 25) return policy;
        var manual = overrides(agent);
        boolean high = leverage >= 50;
        BigDecimal risk = policy.effectiveRiskFraction();
        BigDecimal firstFloor = policy.costFraction().multiply(new BigDecimal("1.25"))
                .divide(risk, MathContext.DECIMAL128).max(new BigDecimal(high ? "0.65" : "0.70"));
        BigDecimal secondFloor = new BigDecimal(high ? "1.35" : "1.40");
        BigDecimal thirdFloor = new BigDecimal(high ? "2.10" : "2.20");
        BigDecimal gap2 = new BigDecimal(high ? "0.50" : "0.55");
        BigDecimal gap3 = new BigDecimal(high ? "0.65" : "0.70");
        BigDecimal first = policy.tp1R();
        BigDecimal second = policy.tp2R();
        BigDecimal third = policy.tp3R();

        // A fixed later target limits how far out an earlier generated target can be placed.
        if (!manual.containsKey("tp1R")) {
            first = first.min(roeCapR(high ? 30 : 32, leverage, risk)).max(firstFloor);
            if (manual.containsKey("tp2R")) first = first.min(second.subtract(gap2));
            else if (manual.containsKey("tp3R")) first = first.min(third.subtract(gap3).subtract(gap2));
            if (first.compareTo(firstFloor) < 0) throw new LeveragePolicyConflict(leverage);
        }
        if (!manual.containsKey("tp2R")) {
            BigDecimal minimum = secondFloor.max(first.add(gap2));
            second = second.min(roeCapR(high ? 60 : 65, leverage, risk)).max(minimum);
            if (manual.containsKey("tp3R")) second = second.min(third.subtract(gap3));
            if (second.compareTo(minimum) < 0) throw new LeveragePolicyConflict(leverage);
        }
        if (!manual.containsKey("tp3R")) {
            third = third.min(roeCapR(high ? 95 : 105, leverage, risk)).max(thirdFloor).max(second.add(gap3));
        }

        BigDecimal lock1 = policy.stage1LockR();
        BigDecimal lock2 = policy.stage2LockR();
        if (lock1.compareTo(first) >= 0) {
            if (manual.containsKey("stage1LockR")) throw new LeveragePolicyConflict(leverage);
            lock1 = first.multiply(new BigDecimal("0.45"));
        }
        if (lock2.compareTo(second) >= 0) {
            if (manual.containsKey("stage2LockR")) throw new LeveragePolicyConflict(leverage);
            lock2 = first;
        }

        BigDecimal firstPct = policy.tp1Pct();
        BigDecimal secondPct = policy.tp2Pct();
        BigDecimal stageLimit = BigDecimal.valueOf(40);
        BigDecimal combinedLimit = BigDecimal.valueOf(80);
        if (!manual.containsKey("tp1Pct")) {
            firstPct = firstPct.min(stageLimit);
            if (manual.containsKey("tp2Pct")) firstPct = firstPct.min(combinedLimit.subtract(secondPct));
        }
        if (!manual.containsKey("tp2Pct")) {
            secondPct = secondPct.min(stageLimit).min(combinedLimit.subtract(firstPct));
        }
        if (firstPct.signum() <= 0 || secondPct.signum() <= 0) throw new LeveragePolicyConflict(leverage);
        return policy.withLadder(first, second, third, firstPct, secondPct, lock1, lock2);
    }

    static final class LeveragePolicyConflict extends SingleSymbolLiveEntry.EntryRiskException {
        LeveragePolicyConflict(int leverage) {
            super("ENTRY_EXIT_POLICY_CONFLICT: " + leverage + "x 止盈目标、锁盈位置或分仓比例与手填参数冲突");
        }
    }

    private static void validateStopTargets(ExitPolicy policy) {
        if (policy.stage1LockR().compareTo(policy.tp1R()) >= 0 || policy.stage2LockR().compareTo(policy.tp2R()) >= 0)
            throw new IllegalArgumentException("Each staged stop must stay below its corresponding profit target");
    }

    public ExitPolicy resolve(TradingAgentEntity agent, String symbol) { return describe(agent, symbol).policy(); }

    public ExitPolicy resolveForAccount(TradingAgentEntity agent, String symbol) {
        return describeForAccount(agent, symbol).policy();
    }

    /** No I/O. Suitable for rendering the editor and validating a pending configuration. */
    public Resolved describe(TradingAgentEntity agent, String symbol) {
        return describe(overrides(agent), symbol);
    }

    Resolved describe(Map<String, String> overrides, String symbol) {
        Map<String, String> values = new LinkedHashMap<>(DEFAULTS);
        Map<String, String> sources = new LinkedHashMap<>();
        DEFAULTS.keySet().forEach(k -> sources.put(k, "SYSTEM"));
        apply(properties.getExitDefaults(), "SYSTEM", values, sources);
        String instrument = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if ("BTC-USDT-SWAP".equals(instrument))
            apply(Map.of("slipPct", "0.01"), "SYMBOL", values, sources);
        properties.getExitSymbols().forEach((name, settings) -> {
            if (instrument.equalsIgnoreCase(name)) apply(settings, "SYMBOL", values, sources);
        });
        Map<String, String> inherited = Map.copyOf(values);
        apply(overrides, "AGENT", values, sources);
        sources.compute("feePct", (k, source) -> source + "_FALLBACK");
        // Parsing integers explicitly avoids Jackson silently truncating non-integral JSON numbers.
        for (String field : new String[]{"singleTpLevel", "postOnlyMaxRetries"}) {
            try {
                values.put(field, Integer.toString(new BigDecimal(values.get(field)).intValueExact()));
            } catch (ArithmeticException invalid) {
                throw new IllegalArgumentException(field + " must be a whole number");
            }
        }
        values.put("feeSource", sources.get("feePct"));
        validateManualStrategy(overrides);
        ExitPolicy policy;
        try {
            policy = ExitPolicy.JSON.convertValue(values, ExitPolicy.class);
        } catch (IllegalArgumentException invalid) {
            // A valid partial ladder can conflict with illustrative defaults, e.g. a manual 80% TP1.
            // Only the execution-time merge supplies its actual missing strategy fields.
            for (String field : STRATEGY_FIELDS) {
                if (!field.equals("rPct") && overrides.containsKey(field)) {
                    values.put(field, inherited.get(field));
                    sources.put(field, "PENDING_VALIDATION");
                }
            }
            policy = ExitPolicy.JSON.convertValue(values, ExitPolicy.class);
        }
        return new Resolved(policy, Map.copyOf(sources));
    }

    private static void validateManualStrategy(Map<String, String> overrides) {
        Map<String, BigDecimal> manual = new LinkedHashMap<>();
        for (String field : STRATEGY_FIELDS) {
            if (!overrides.containsKey(field)) continue;
            BigDecimal value = new BigDecimal(overrides.get(field));
            if (!field.startsWith("stage") && value.signum() <= 0)
                throw new IllegalArgumentException(field + " must be positive");
            manual.put(field, value);
        }
        if (manual.getOrDefault("tp1Pct", BigDecimal.ZERO).add(manual.getOrDefault("tp2Pct", BigDecimal.ZERO))
                .compareTo(BigDecimal.valueOf(100)) >= 0)
            throw new IllegalArgumentException("TP1 and TP2 must leave a positive remainder for TP3");
        BigDecimal previous = BigDecimal.ZERO;
        for (String field : List.of("tp1R", "tp2R", "tp3R")) {
            if (!manual.containsKey(field)) continue;
            if (manual.get(field).compareTo(previous) <= 0)
                throw new IllegalArgumentException("Manual profit targets must be increasing");
            previous = manual.get(field);
        }
        for (int stage = 1; stage <= 2; stage++) {
            var lock = manual.get("stage" + stage + "LockR");
            var target = manual.get("tp" + stage + "R");
            if (lock != null && target != null && lock.compareTo(target) >= 0)
                throw new IllegalArgumentException("Manual stop lock must stay below the profit target");
        }
        if (manual.containsKey("stage2LockR") && manual.get("stage2LockR").compareTo(
                manual.getOrDefault("stage1LockR", BigDecimal.ZERO)) < 0)
            throw new IllegalArgumentException("Manual stop locks must be non-decreasing");
    }

    public Resolved describeForAccount(TradingAgentEntity agent, String symbol) {
        Resolved configured = describe(agent, symbol);
        if (fees == null || agent.getUserName() == null || agent.getUserName().isBlank()) return configured;
        try {
            BigDecimal actualFee = AuthUserContext.callAs(agent.getUserName(),
                    () -> fees.feeRatesForBoundAccount(symbol).taker().movePointRight(2));
            ExitPolicy policy = configured.policy().withFeePct(actualFee);
            Map<String, String> sources = new LinkedHashMap<>(configured.sources());
            sources.put("feePct", policy.feeSource());
            return new Resolved(policy, Map.copyOf(sources));
        } catch (RuntimeException unavailable) {
            return configured;
        }
    }

    static Map<String, String> overrides(TradingAgentEntity agent) {
        if (agent == null || agent.getExitPolicyOverrides() == null || agent.getExitPolicyOverrides().isBlank())
            return Map.of();
        try {
            return ExitPolicy.JSON.readValue(agent.getExitPolicyOverrides(), STRING_MAP);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Invalid stored fixed-symbol exit overrides", ex);
        }
    }

    public void setLegacyRisk(TradingAgentEntity agent, String symbol, BigDecimal slPct) {
        var overrides = new LinkedHashMap<>(overrides(agent));
        overrides.put("rPct", slPct.toPlainString());
        setOverrides(agent, symbol, overrides);
    }

    public void setOverrides(TradingAgentEntity agent, String symbol, Map<String, String> overrides) {
        Map<String, String> normalized = new LinkedHashMap<>();
        apply(overrides, "AGENT", normalized, new LinkedHashMap<>());
        describe(normalized, symbol);
        try {
            agent.setExitPolicyOverrides(normalized.isEmpty() ? null : ExitPolicy.JSON.writeValueAsString(normalized));
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Invalid fixed-symbol exit overrides", ex);
        }
    }

    private static void apply(Map<String, String> layer, String source, Map<String, String> values,
                              Map<String, String> sources) {
        layer.forEach((key, raw) -> {
            String normalized = key.replace("-", "").replace("_", "");
            String field = DEFAULTS.keySet().stream().filter(candidate -> candidate.equalsIgnoreCase(normalized))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown exit policy field: " + key));
            if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Empty exit policy field: " + key);
            String value = raw.trim();
            if (field.endsWith("Type")) {
                value = value.toUpperCase(Locale.ROOT);
            } else {
                if (value.length() > 32 || !value.matches("[0-9]{1,12}(\\.[0-9]{1,12})?"))
                    throw new IllegalArgumentException("Invalid decimal in exit policy: " + key);
            }
            values.put(field, value);
            sources.put(field, source);
        });
    }
}

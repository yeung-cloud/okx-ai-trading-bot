package com.example.quant.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The model selects evidence and a falsification criterion. Text, identities and citations are resolved locally. */
final class ResearchAnalyst {
    static final String PROMPT_VERSION = "analyst-v1";
    static final String SYSTEM = """
            You are a read-only market research analyst. Compare with the supplied program direction at the
            observation time. Use only the provided evidence. Do not submit orders, parameters, URLs or free text.
            Return one JSON object, no extra keys:
            direction LONG, SHORT or NEUTRAL; confidence integer 0..100;
            dissent true only for an opposite directional call, false for NEUTRAL or agreement;
            holdingDissent true only if the stage is HOLD_REVIEW and dissent is true;
            support array of 1..4 distinct usable evidence IDs supporting your view;
            counterargument one different usable evidence ID representing the strongest opposing consideration;
            the program direction D1 may only support agreement and cannot oppose agreement;
            citations array exactly containing all support and counterargument IDs;
            missing array exactly containing the supplied missing IDs;
            invalidation one code from invalidations;
            reviewOrigins array of 0..4 story IDs to check for possible source dependence or retraction.
            Publisher labels in links are report-local aliases. Equal labels identify the same publisher host.
            A review flag cannot elevate an unverified source. Never count reposts as independent confirmation.
            """;
    private static final Set<String> KEYS = Set.of("direction", "confidence", "dissent", "holdingDissent",
            "support", "counterargument", "citations", "missing", "invalidation", "reviewOrigins");
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("direction", "程序方向"), Map.entry("referencePrice", "参考价"),
            Map.entry("regime", "行情状态"), Map.entry("longScore", "多方评分"),
            Map.entry("shortScore", "空方评分"), Map.entry("score", "候选评分"),
            Map.entry("pnlR", "浮动盈亏 R"), Map.entry("contractPermissions", "合约权限"),
            Map.entry("top10Pct", "前十地址占总供应量百分比"), Map.entry("developerActivity", "开发者活动"),
            Map.entry("news", "新闻原始来源"), Map.entry("origin", "可核验的新闻源头"),
            Map.entry("scout", "同轮市场快照"), Map.entry("spread", "买卖价差 bps"),
            Map.entry("depthChange", "深度变化 %"), Map.entry("priceChange", "价格变化 %"),
            Map.entry("cvd60s", "60 秒主动成交净量"), Map.entry("printMultiple", "大单倍数"),
            Map.entry("rvol", "相对成交量"), Map.entry("move5m", "5 分钟涨跌幅 %"),
            Map.entry("oi1h", "持仓量 1 小时变化率"), Map.entry("funding", "资金费率"),
            Map.entry("fundingLast", "最近一次已结算资金费率"));

    record Opinion(String status, String model, String promptVersion, String direction, boolean dissent,
                   boolean holdingDissent, Integer confidence, List<String> support, String counterargument,
                   List<String> missing, String invalidation, List<String> citations, List<String> reviewOrigins) {}

    private ResearchAnalyst() {}

    static String prompt(ResearchCase c, ObjectMapper json) {
        var root = json.createObjectNode().put("symbol", c.symbol()).put("stage", c.stage())
                .put("asOf", c.asOf().toString()).put("programDirection", c.programDirection());
        var evidence = root.putArray("evidence");
        var missing = root.putArray("missing");
        for (var f : c.evidence()) {
            if ("D2".equals(f.id())) continue; // the actual entry or limit price is local only
            var item = evidence.addObject().put("id", f.id()).put("field", f.field()).put("status", f.status());
            if (f.usable()) item.put("value", f.value());
            else if (!"NOT_APPLICABLE".equals(f.status())) missing.add(f.id());
        }
        var options = root.putArray("invalidations");
        invalidations(c).keySet().forEach(options::add);
        var stories = root.putArray("stories");
        var hosts = new LinkedHashMap<String, String>();
        for (var s : c.narrative().stories()) {
            var links = stories.addObject().put("id", s.id()).put("reposts", s.reposts())
                    .put("status", s.status()).putArray("links");
            for (var link : s.links().stream().limit(2).toList()) {
                var item = links.addObject().put("status", link.status());
                if (link.url() != null) item.put("publisher", publisher(hosts, link.url()));
                if (link.originUrl() != null) item.put("originPublisher", publisher(hosts, link.originUrl()));
            }
        }
        String payload = root.toString();
        if (payload.length() > 8192) throw new IllegalArgumentException("Oversized research prompt");
        return payload;
    }

    private static String publisher(Map<String, String> hosts, String url) {
        String host = URI.create(url).getHost().replaceFirst("^www\\.", "");
        return hosts.computeIfAbsent(host, value -> "P" + (hosts.size() + 1));
    }

    static Opinion validate(ResearchCase c, String model, JsonNode answer) {
        try {
            check(answer != null && answer.isObject() && answer.size() == KEYS.size());
            for (var key : KEYS) check(answer.hasNonNull(key));
            String side = text(answer.path("direction"));
            check(Set.of("LONG", "SHORT", "NEUTRAL").contains(side));
            var confidence = answer.path("confidence");
            check(confidence.isIntegralNumber() && confidence.canConvertToInt()
                    && confidence.intValue() >= 0 && confidence.intValue() <= 100);
            boolean dissent = !"NEUTRAL".equals(side) && !side.equals(c.programDirection());
            check(bool(answer.path("dissent")) == dissent && bool(answer.path("holdingDissent")) == (dissent && c.holding()));

            var available = new LinkedHashMap<String, Evidence>();
            c.evidence().stream().filter(Evidence::usable).filter(f -> !"D2".equals(f.id()))
                    .forEach(f -> available.put(f.id(), f));
            List<String> supports = ids(answer.path("support"), 1, 4);
            String counter = text(answer.path("counterargument"));
            check(available.keySet().containsAll(supports) && available.containsKey(counter) && !supports.contains(counter));
            check(side.equals(c.programDirection()) ? !"D1".equals(counter) : !supports.contains("D1"));
            var cited = ids(answer.path("citations"), 2, 5);
            check(cited.size() == supports.size() + 1 && cited.contains(counter) && cited.containsAll(supports));
            var missing = ids(answer.path("missing"), 0, c.evidence().size());
            var gaps = gaps(c);
            check(missing.size() == gaps.size() && gaps.stream().allMatch(f -> missing.contains(f.id())));
            var options = invalidations(c);
            String condition = text(answer.path("invalidation"));
            check(options.containsKey(condition));
            var review = ids(answer.path("reviewOrigins"), 0, 4);
            check(c.narrative().stories().stream().map(Narrative.Story::id).toList().containsAll(review));
            return new Opinion("VALID", model, PROMPT_VERSION, side, dissent, dissent && c.holding(),
                    confidence.intValue(), supports.stream().map(available::get).map(ResearchAnalyst::label).toList(),
                    counterargument(available.get(counter)), gaps.stream().map(ResearchAnalyst::label).toList(),
                    options.get(condition), cited, review);
        } catch (IllegalArgumentException invalid) {
            return rules(c, "INVALID", model);
        }
    }

    static Opinion rules(ResearchCase c, String status, String model) {
        String score = "LONG".equals(c.programDirection()) ? "D4" : "D5";
        String opposing = c.holding() ? "D6" : "D4".equals(score) ? "D5" : "D4";
        var supports = c.evidence().stream().filter(Evidence::usable)
                .filter(f -> "D1".equals(f.id()) || score.equals(f.id())).toList();
        var counter = c.evidence().stream().filter(Evidence::usable)
                .filter(f -> opposing.equals(f.id())).findFirst();
        var references = new ArrayList<>(supports.stream().map(Evidence::id).toList());
        counter.map(Evidence::id).filter(id -> !references.contains(id)).ifPresent(references::add);
        return new Opinion(status, model, PROMPT_VERSION, "NEUTRAL", false, false, null,
                supports.stream().map(ResearchAnalyst::label).toList(),
                counter.map(ResearchAnalyst::counterargument).orElse("未取得反向评分，无法验证原方向的相对优势。"),
                gaps(c).stream().map(ResearchAnalyst::label).toList(),
                invalidations(c).values().iterator().next(), List.copyOf(references), List.of());
    }

    private static List<Evidence> gaps(ResearchCase c) {
        return c.evidence().stream().filter(f -> !f.usable() && !"NOT_APPLICABLE".equals(f.status())).toList();
    }

    private static Map<String, String> invalidations(ResearchCase c) {
        var choices = new LinkedHashMap<String, String>();
        if (c.holding()) choices.put("HOLDING_RECOVERY", "持仓浮动盈亏恢复为非负时，浮亏复核条件失效。");
        if (has(c, "D4") && has(c, "D5")) choices.put("SCORE_FLIP", "下一次可见的多空评分排序反转时重新评估。");
        if (has(c, "M4")) choices.put("FLOW_FLIP", "下一段主动成交净量反向时重新评估。");
        if (c.narrative().independentCount() > 0) choices.put("RETRACTION", "原始消息撤回或出现相反证据时失效。");
        if (c.chain().fields().stream().anyMatch(Evidence::usable)) choices.put("CHAIN_CHANGE", "链上证据过期或发生冲突时失效。");
        choices.put("PROGRAM_CHANGE", "下一次可见的程序方向改变时重新评估。");
        return choices;
    }

    private static boolean has(ResearchCase c, String id) {
        return c.evidence().stream().anyMatch(f -> id.equals(f.id()) && f.usable());
    }

    private static String label(Evidence f) {
        return "[" + f.id() + "] " + LABELS.getOrDefault(f.field(), f.field()) + " "
                + (f.usable() ? f.value() : f.status());
    }

    private static String counterargument(Evidence f) {
        String reason = switch (f.field()) {
            case "direction" -> "原程序仍给出明确方向，当前异议尚未得到程序印证。";
            case "longScore", "shortScore" -> "需结合另一侧评分比较，单边得分不足以证明方向优势。";
            case "regime" -> "行情状态一旦转换，当前方向判断可能失效。";
            case "pnlR" -> "当前持仓承受浮亏，原方向尚未得到价格验证。";
            case "news" -> "原始消息可能修订，消息倾向本身无法证明价格走势。";
            case "developerActivity", "top10Pct", "contractPermissions" ->
                    "地址行为或权限无法单独说明资金意图，链上解释存在不确定性。";
            case "spread", "depthChange" -> "流动性变化可能抵消方向优势。";
            default -> "当前观察只覆盖有限时段，后续反向变化可能推翻判断。";
        };
        return label(f) + "。" + reason;
    }

    private static List<String> ids(JsonNode n, int min, int max) {
        check(n.isArray() && n.size() >= min && n.size() <= max);
        var ids = new ArrayList<String>();
        for (var item : n) ids.add(text(item));
        check(ids.size() == new HashSet<>(ids).size());
        return List.copyOf(ids);
    }

    private static String text(JsonNode n) {
        check(n.isTextual() && n.textValue().length() <= 24);
        return n.textValue();
    }

    private static boolean bool(JsonNode n) { check(n.isBoolean()); return n.booleanValue(); }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid research answer");
    }
}

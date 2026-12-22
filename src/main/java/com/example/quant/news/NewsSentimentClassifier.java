package com.example.quant.news;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class NewsSentimentClassifier {
    static final int MAX_DECAY_MINUTES = 1440;
    private static final Pattern POSITIVE = Pattern.compile(
            "etf.{0,28}(approv|greenlight|获批|批准|通过)|(?:approv|greenlight|批准).{0,30}etf|降息|"
            + "rate cuts?|cuts? (?:interest )?rates?|机构.{0,8}(增持|买入)|institution.{0,28}(buy|bought|accumulat|increas)|"
            + "暴涨|飙升|surge[sd]?|soar[sd]?", Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATIVE = Pattern.compile(
            "sec.{0,24}(起诉|su(?:es?|ed|ing)|lawsuit|charges)|黑客|被盗|遭窃|\\b(?:hack(?:s|ed|ers?|ing)?|exploit(?:ed|s)?|stolen)\\b|"
            + "(?:暂停|停止).{0,4}(?:提币|提现)|(?:suspend|halt|pause).{0,18}withdraw|withdrawals? (?:suspend|halt|pause)|"
            + "加息|rate hikes?|rais(?:es?|ed) (?:interest )?rates?|cpi.{0,25}(高于预期|超预期|hotter|above|higher)|hotter.{0,20}cpi|"
            + "暴雷|爆雷|bankrupt|delist|下架|下线.{0,6}交易对", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNCERTAIN = Pattern.compile(
            "未获批|尚未批准|否认.{0,10}(黑客|被盗|增持|暴雷)|并未.{0,6}(被盗|增持|降息|加息)|"
            + "den(?:ies|ied).{0,20}(?:hack|approv|breach)|(?:etf|approval).{0,20}(?:denied|rejected)|"
            + "(?:unlikely|rules? out|no plans?).{0,20}(?:rate cut|rate hike|approv)|[?？]$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MACRO = Pattern.compile(
            "央行|美联储|(?:fed|central bank|ecb)\\b|cpi.{0,25}(高于预期|超预期|hotter|above|higher)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> COMMON_TICKERS = Set.of("BTC","ETH","SOL","BNB","XRP","DOGE","BNBCHAIN",
            "ADA","LTC","DOT","AVAX","SUI","TRX","XLM","TON","SHIB","PEPE","LINK","BCH","XMR","ZEC","AAVE","APT");
    private static final Pattern TICKER = Pattern.compile("(?<![A-Za-z0-9])(?:\\$|#)?([A-Z0-9]{2,14})(?![A-Za-z0-9])");
    private static final Set<String> NON_TICKERS = Set.of(
            "OKX","ETF","ETFS","SEC","US","USA","EU","UK","CPI","FOMC","FED","USD","USDT","USDC",
            "SWAP","SPOT","CEO","CTO","CFO","API","DAO","TVL","NFT","ATH","AUM","IPO","GDP","PCE","APR",
            "THE","TO","AND","FOR","OF","IN","AN","ON","BY","AT","AI","RSS","BREAKING","NEWS","NEW","UPDATE");
    private static final Map<String,String> ALIASES = Map.ofEntries(
            Map.entry("bitcoin","BTC"), Map.entry("比特币","BTC"), Map.entry("ethereum","ETH"), Map.entry("ether","ETH"),
            Map.entry("以太坊","ETH"), Map.entry("solana","SOL"), Map.entry("索拉纳","SOL"),
            Map.entry("dogecoin","DOGE"), Map.entry("狗狗币","DOGE"), Map.entry("ripple","XRP"),
            Map.entry("cardano","ADA"), Map.entry("litecoin","LTC"), Map.entry("莱特币","LTC"));

    record Label(String sentiment, int impact, String scope, List<String> symbols, int decayMinutes, String summary) {}

    Label classify(NewsHeadline item) {
        return rules(item);
    }

    static String base(String value) {
        return value == null ? "" : value.strip().toUpperCase(Locale.ROOT).split("[-/]", 2)[0];
    }

    static Label rules(NewsHeadline item) {
        return rules(item, true);
    }

    static Label rules(NewsHeadline item, boolean verifiedFeedScope) {
        String title = item.title();
        boolean uncertain = UNCERTAIN.matcher(title).find();
        boolean positive = !uncertain && POSITIVE.matcher(title).find();
        boolean negative = !uncertain && NEGATIVE.matcher(title).find();
        String direction = positive == negative ? "NEUTRAL" : positive ? "BULLISH" : "BEARISH";
        Set<String> symbols = new LinkedHashSet<>();
        item.symbols().stream().map(NewsSentimentClassifier::base).filter(t -> t.matches("[A-Z0-9]{1,16}")).forEach(symbols::add);
        String lower = title.toLowerCase(Locale.ROOT);
        ALIASES.forEach((name, symbol) -> {
            if (Pattern.compile("(?<![a-z])" + Pattern.quote(name) + "(?![a-z])").matcher(lower).find()) symbols.add(symbol);
        });
        boolean allCaps = title.equals(title.toUpperCase(Locale.ROOT)) && title.chars().allMatch(c -> c < 128);
        Matcher tokens = TICKER.matcher(title);
        while (tokens.find()) {
            String token = tokens.group(1);
            boolean marked = tokens.group().startsWith("$") || tokens.group().startsWith("#")
                    || title.startsWith("-USDT", tokens.end()) || title.startsWith("/USDT", tokens.end());
            if ((!allCaps || marked || COMMON_TICKERS.contains(token)) && !NON_TICKERS.contains(token)
                    && !token.matches("[0-9]+")) symbols.add(token);
        }
        // 保留原始行情新闻的全局门控。旧 AI 记录缺失原始币种，不能据此扩大影响范围。
        String scope = MACRO.matcher(title).find() || verifiedFeedScope && symbols.isEmpty() ? "GLOBAL"
                : symbols.isEmpty() ? "UNKNOWN" : "SYMBOL";
        return new Label(direction, positive || negative ? 4 : 1, scope,
                symbols.stream().sorted().limit(24).toList(), positive || negative ? 120 : 30, title);
    }
}

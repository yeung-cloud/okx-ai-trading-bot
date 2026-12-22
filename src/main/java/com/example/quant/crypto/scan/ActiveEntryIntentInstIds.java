package com.example.quant.crypto.scan;

import java.util.Set;

/**
 * 仅供程序策略提供待跟踪的合约。扫描器在既有深度分析与交付限额内预留名额，
 * 不放宽交易门控。历史模型等待意图不参与扫描排序。
 */
@FunctionalInterface
public interface ActiveEntryIntentInstIds {

    /** 未终结的等待意图对应的 instId；实现方不可抛异常，无数据时返回空集合。 */
    Set<String> currentInstIds();
}

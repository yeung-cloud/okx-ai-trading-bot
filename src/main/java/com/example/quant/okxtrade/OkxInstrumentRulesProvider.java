package com.example.quant.okxtrade;

public interface OkxInstrumentRulesProvider {
    OkxInstrumentRules rules(String instId);

    /** Returns a fresh public snapshot without initiating a refresh. Not for final approval. */
    default OkxInstrumentRules cachedRules(String instId) { return null; }
}

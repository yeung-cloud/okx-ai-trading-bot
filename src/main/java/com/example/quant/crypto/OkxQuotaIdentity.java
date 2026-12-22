package com.example.quant.crypto;

import com.example.quant.config.TradingMode;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Correlate the signed config response with subsequent requests to UID-limited endpoints.
 * Only process-local opaque identifiers. Never authorizes any operation, stores credentials,
 * or substitutes a cached position mode. Unknown identities compete with every UID.
 */
final class OkxQuotaIdentity {
    private static final long LIFETIME = TimeUnit.MINUTES.toNanos(2);
    private record Observation(String account,long received) {}
    private final LinkedHashMap<String,Observation> identities = new LinkedHashMap<>();

    synchronized void observe(TradingMode mode,String key,JsonNode response) {
        if (mode == null || key == null || key.isBlank()) return;
        String ref = opaque(mode,key);
        identities.remove(ref);
        if (response == null || !"0".equals(response.path("code").asText())
                || !response.path("data").isArray() || response.path("data").size()!=1) return;
        String uid = response.path("data").path(0).path("uid").asText("");
        if (!uid.matches("[1-9][0-9]{0,31}")) return;
        identities.put(ref,new Observation(opaque(mode,uid),System.nanoTime()));
        if (identities.size()>256) identities.remove(identities.keySet().iterator().next());
    }

    synchronized String quota(TradingMode mode,String key) {
        if (mode == null || key == null || key.isBlank()) return "";
        String ref = opaque(mode,key);
        var entry = identities.get(ref);
        if (entry == null) return "";
        if (System.nanoTime()-entry.received() >= LIFETIME) {
            identities.remove(ref);
            return "";
        }
        return entry.account();
    }

    private static String opaque(TradingMode mode,String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((byte) mode.ordinal());
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
}

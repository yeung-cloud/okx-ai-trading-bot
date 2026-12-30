package com.example.quant.auth;

import com.example.quant.config.TradingMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.function.Function;
import java.util.Optional;

/** One random server-side key per explicit pair of local user IDs. No name-based auto enrollment. */
@Component
public final class TerminalLinks {
    public static final String HEADER = "X-Quant-Peer-Proof";
    static final String PREFIX = "peer.";
    private static final int PROOF_SECONDS = 10;
    private final TradingMode mode;
    private final Map<String, Link> links = new HashMap<>();

    TerminalLinks(@Value("${trading.mode:DISABLED}") TradingMode mode,
                  @Value("${quant.terminal.paired:false}") boolean paired,
                  @Value("${quant.terminal.links:}") String configured) {
        this.mode = mode;
        if (!paired || configured.isBlank()) return;
        var keys = new HashSet<String>();
        var ids = new HashSet<Long>();
        for (String entry : configured.split(";", -1)) {
            var parts = entry.split(":", -1);
            if (parts.length != 4 || !parts[0].matches("[1-9][0-9]{0,17}")
                    || !parts[1].matches("USER|ADMIN") || parts[2].isBlank()
                    || !parts[3].matches("[a-zA-Z0-9_-]{43}") || !keys.add(parts[3])
                    || !ids.add(Long.valueOf(parts[0])) || links.containsKey(parts[2])) {
                throw new IllegalArgumentException("Invalid terminal links");
            }
            links.put(parts[2], new Link(Long.parseLong(parts[0]), AuthRole.valueOf(parts[1]), parts[2],
                    new SecretKeySpec(Base64.getUrlDecoder().decode(parts[3]), "HmacSHA256")));
        }
    }

    boolean canIssue(AuthUserEntity user) {
        Link link = links.get(user.getUsername());
        return mode == TradingMode.DEMO && link != null && link.matches(user);
    }

    String proof(AuthUserEntity user, String token, long now) {
        if (!canIssue(user)) return null;
        return now + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(links.get(user.getUsername()).sign(token, now));
    }

    AuthSessionResponse verify(String token, String proof, long now,
                               Function<String, Optional<AuthUserEntity>> lookup) {
        if (mode != TradingMode.LIVE || token == null || !token.matches("peer\\.[a-zA-Z0-9_-]{43}")
                || proof == null || !proof.matches("[0-9]{1,15}\\.[a-zA-Z0-9_-]{43}"))
            return AuthSessionResponse.unauthenticated();
        int separator = proof.indexOf('.');
        long issued = Long.parseLong(proof.substring(0, separator));
        long expires = issued + PROOF_SECONDS * 1000L;
        if (issued > now || expires <= now) return AuthSessionResponse.unauthenticated();
        byte[] supplied = Base64.getUrlDecoder().decode(proof.substring(separator + 1));
        for (Link link : links.values()) {
            if (!MessageDigest.isEqual(link.sign(token, issued), supplied)) continue;
            return lookup.apply(link.name()).filter(link::matches)
                    .map(u -> new AuthSessionResponse(true, token, u.getUsername(), expires, u.getRole().name()))
                    .orElseGet(AuthSessionResponse::unauthenticated);
        }
        return AuthSessionResponse.unauthenticated();
    }

    private record Link(long id, AuthRole role, String name, SecretKeySpec key) {
        boolean matches(AuthUserEntity u) {
            return u.isEnabled() && u.getId() != null && u.getId() == id
                    && u.getRole() == role && name.equals(u.getUsername());
        }

        byte[] sign(String token, long time) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(key);
                return mac.doFinal(("LIVE\n" + name + "\n" + role + "\n" + token + "\n" + time)
                        .getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Peer verification unavailable", e);
            }
        }
    }
}

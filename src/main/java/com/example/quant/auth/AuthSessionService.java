package com.example.quant.auth;

import com.example.quant.config.AuthProperties;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class AuthSessionService {
    private final AuthUserService authUserService;
    private final AuthProperties authProperties;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private final Map<String, String> parents = new ConcurrentHashMap<>();
    private TerminalLinks links;

    @Autowired
    void configureLinks(TerminalLinks links) {
        this.links = links;
    }

    @Autowired
    public AuthSessionService(AuthUserService authUserService, AuthProperties authProperties) {
        this(authUserService, authProperties, Clock.systemUTC());
    }

    AuthSessionService(AuthUserService authUserService, AuthProperties authProperties, Clock clock) {
        this.authUserService = authUserService;
        this.authProperties = authProperties;
        this.clock = clock;
    }

    public AuthSessionResponse login(AuthLoginRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("用户名或密码错误");
        }
        AuthUserEntity user = authUserService.authenticate(request.username(), request.password())
                .orElseThrow(() -> new IllegalArgumentException("用户名或密码错误"));
        return issueSession(user);
    }

    public AuthSessionResponse register(AuthRegisterRequest request) {
        AuthUserEntity user = authUserService.registerUser(request);
        return issueSession(user);
    }

    private AuthSessionResponse issueSession(AuthUserEntity user) {
        cleanupExpired();
        String token = newToken();
        Instant expiresAt = clock.instant().plusSeconds(authProperties.effectiveSessionTtlMinutes() * 60L);
        String peer = links != null && links.canIssue(user) ? TerminalLinks.PREFIX + newToken() : null;
        sessions.put(token, new Session(user.getUsername(), expiresAt, peer));
        if (peer != null) parents.put(peer, token);
        return new AuthSessionResponse(true, token, user.getUsername(), expiresAt.toEpochMilli(), user.getRole().name());
    }

    public AuthSessionResponse peerSession(String token) {
        Session parent = unexpiredSession(token);
        if (parent == null || parent.peer() == null) return AuthSessionResponse.unauthenticated();
        return enabledUser(token, parent).filter(links::canIssue)
                .map(u -> new AuthSessionResponse(true, parent.peer(), u.getUsername(),
                        parent.expiresAt().toEpochMilli(), u.getRole().name()))
                .orElseGet(AuthSessionResponse::unauthenticated);
    }

    String peerProof(String peer) {
        String token = parents.get(peer);
        Session parent = unexpiredSession(token);
        if (parent == null || !peer.equals(parent.peer())) return null;
        return enabledUser(token, parent).map(u -> links.proof(u, peer, clock.instant().toEpochMilli())).orElse(null);
    }

    public AuthSessionResponse session(String token, String proof) {
        if (token == null || !token.startsWith(TerminalLinks.PREFIX)) return session(token);
        return links == null ? AuthSessionResponse.unauthenticated()
                : links.verify(token, proof, clock.instant().toEpochMilli(), authUserService::findEnabledUser);
    }

    public AuthSessionResponse session(String token) {
        Session session = unexpiredSession(token);
        if (session == null) {
            return AuthSessionResponse.unauthenticated();
        }
        return enabledUser(token, session)
                .map(user -> new AuthSessionResponse(true, token, session.username(), session.expiresAt().toEpochMilli(), user.getRole().name()))
                .orElseGet(AuthSessionResponse::unauthenticated);
    }

    public boolean isAuthenticated(String token) {
        return currentUser(token).isPresent();
    }

    public Optional<String> currentUsername(String token) {
        return currentUser(token).map(AuthUserEntity::getUsername);
    }

    Optional<AuthUserEntity> currentUser(String token) {
        Session session = unexpiredSession(token);
        return session == null ? Optional.empty() : enabledUser(token, session);
    }

    public void logout(String token) {
        if (token != null) {
            Session removed = sessions.remove(token);
            if (removed != null && removed.peer() != null) parents.remove(removed.peer(), token);
        }
    }

    private Session unexpiredSession(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Session session = sessions.get(token);
        if (session == null) {
            return null;
        }
        if (!session.expiresAt().isAfter(clock.instant())) {
            logout(token);
            return null;
        }
        return session;
    }

    private Optional<AuthUserEntity> enabledUser(String token, Session session) {
        Optional<AuthUserEntity> user = authUserService.findEnabledUser(session.username());
        if (user.isEmpty()) {
            logout(token);
        }
        return user;
    }

    private void cleanupExpired() {
        Instant now = clock.instant();
        Iterator<Map.Entry<String, Session>> iterator = sessions.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.getValue().expiresAt().isAfter(now)) {
                logout(entry.getKey());
            }
        }
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record Session(String username, Instant expiresAt, String peer) {
    }
}

package com.example.quant.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Nginx internal subrequest. Only a live parent session can authorize a peer request. */
@RestController
public class PeerAuthorizationController {
    private final AuthSessionService sessions;

    public PeerAuthorizationController(AuthSessionService sessions) {
        this.sessions = sessions;
    }

    @GetMapping("/_quant_link")
    public void authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.startsWith("Bearer " + TerminalLinks.PREFIX)) {
            String proof = sessions.peerProof(authorization.substring(7));
            if (proof != null) {
                response.setHeader(TerminalLinks.HEADER, proof);
                response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                return;
            }
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    }
}

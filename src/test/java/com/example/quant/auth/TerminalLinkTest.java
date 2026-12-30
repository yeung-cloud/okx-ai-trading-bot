package com.example.quant.auth;

import com.example.quant.config.AuthProperties;
import com.example.quant.config.TradingMode;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import com.example.quant.controller.AuthController;
import com.example.quant.controller.AccountRiskController;
import com.example.quant.controller.ApiExceptionHandler;
import com.example.quant.risk.AccountRiskGuardService;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.MockMvc;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TerminalLinkTest {
    private final AuthUserService users = mock(AuthUserService.class);
    private final Clock clock = mock(Clock.class);
    private final AuthUserEntity user = new AuthUserEntity();
    private final Instant now = Instant.parse("2026-06-14T00:00:00Z");
    private final String key = "a".repeat(43);
    private AuthSessionService service(TradingMode mode, long id) {
        var s = new AuthSessionService(users, new AuthProperties("owner","fixture",30),clock);
        s.configureLinks(new TerminalLinks(mode,true,id+":USER:owner:"+key));
        return s;
    }
    private String login(AuthSessionService service) {
        user.setUsername("owner"); user.setId(7L); user.setRole(AuthRole.USER); user.setEnabled(true);
        when(clock.instant()).thenReturn(now);
        when(users.authenticate("owner","fixture")).thenReturn(Optional.of(user));
        when(users.findEnabledUser("owner")).thenReturn(Optional.of(user));
        return service.login(new AuthLoginRequest("owner","fixture")).token();
    }
    @Test void separateBearerDoesNotSurviveParentLogoutOrImpersonateAnotherPrincipal() {
        var demo=service(TradingMode.DEMO,7);
        var live=service(TradingMode.LIVE,7);
        var primary=login(demo);
        var peer=demo.peerSession(primary).token();
        assertNotNull(peer);
        assertNotEquals(primary,peer);
        assertEquals(peer,demo.peerSession(primary).token());
        assertFalse(demo.isAuthenticated(peer));
        assertFalse(live.isAuthenticated(primary));
        assertFalse(live.session(peer,null).authenticated());
        var proof=demo.peerProof(peer);
        assertTrue(live.session(peer,proof).authenticated());
        assertFalse(live.session(peer+"x",proof).authenticated());
        assertFalse(demo.session(peer,proof).authenticated());
        assertFalse(service(TradingMode.LIVE,8).session(peer,proof).authenticated());
        user.setRole(AuthRole.ADMIN);
        assertFalse(live.session(peer,proof).authenticated());
        user.setRole(AuthRole.USER);
        demo.logout(primary);
        assertNull(demo.peerProof(peer));
        assertFalse(demo.peerSession(primary).authenticated());
    }
    @Test void unlinkedAndDisabledUsersCannotSwitch() {
        var demo=service(TradingMode.DEMO,9);
        var primary=login(demo);
        assertFalse(demo.peerSession(primary).authenticated());
        var linked=service(TradingMode.DEMO,7);
        var token=login(linked);
        var peer=linked.peerSession(token).token();
        when(users.findEnabledUser("owner")).thenReturn(Optional.empty());
        assertNull(linked.peerProof(peer));
        assertFalse(linked.peerSession(token).authenticated());
    }
    @Test void expiredProofAndExpiredParentAreRejected() {
        var demo=service(TradingMode.DEMO,7);
        var live=service(TradingMode.LIVE,7);
        var peer=demo.peerSession(login(demo)).token();
        var proof=demo.peerProof(peer);
        when(clock.instant()).thenReturn(now.plusSeconds(60));
        assertFalse(live.session(peer,proof).authenticated());
        assertTrue(live.session(peer,demo.peerProof(peer)).authenticated());
        when(clock.instant()).thenReturn(now.plusSeconds(1800));
        assertNull(demo.peerProof(peer));
    }

    @Test void twoAccountPairsRemainIndependentAcrossLogoutAndDifferentDatabaseIds() {
        var demo = new AuthSessionService(users, new AuthProperties("owner","fixture",30), clock);
        var targetUsers = mock(AuthUserService.class);
        var live = new AuthSessionService(targetUsers, new AuthProperties("owner","fixture",30), clock);
        String otherKey = "b".repeat(42) + "A";
        demo.configureLinks(new TerminalLinks(TradingMode.DEMO, true, "7:USER:owner:"+key+";8:ADMIN:manager:"+otherKey));
        live.configureLinks(new TerminalLinks(TradingMode.LIVE, true, "21:ADMIN:manager:"+otherKey+";22:USER:owner:"+key));
        var first = login(demo);
        var other = principal(8L, "manager", AuthRole.ADMIN);
        when(users.authenticate("manager","fixture")).thenReturn(Optional.of(other));
        when(users.findEnabledUser("manager")).thenReturn(Optional.of(other));
        when(targetUsers.findEnabledUser("manager")).thenReturn(Optional.of(principal(21L,"manager",AuthRole.ADMIN)));
        when(targetUsers.findEnabledUser("owner")).thenReturn(Optional.of(principal(22L,"owner",AuthRole.USER)));
        var second = demo.login(new AuthLoginRequest("manager","fixture")).token();
        var a = demo.peerSession(first).token();
        var b = demo.peerSession(second).token();
        assertEquals("owner",live.session(a,demo.peerProof(a)).username());
        assertEquals("manager",live.session(b,demo.peerProof(b)).username());
        assertFalse(live.session(a,demo.peerProof(b)).authenticated());
        demo.logout(first);
        assertNull(demo.peerProof(a));
        assertEquals("ADMIN",live.session(b,demo.peerProof(b)).role());
    }

    private AuthUserEntity principal(long id, String name, AuthRole role) {
        var person = new AuthUserEntity();
        person.setId(id);
        person.setUsername(name);
        person.setEnabled(true);
        person.setRole(role);
        return person;
    }

    private final AuthUserRepository repository = mock(AuthUserRepository.class);
    private final AccountRiskGuardService risk = mock(AccountRiskGuardService.class);

    private MockMvc api(AuthSessionService sessions) {
        var accounts = new AuthUserService(repository, mock(PasswordHasher.class), new AuthProperties("owner","fixture",30));
        return MockMvcBuilders.standaloneSetup(new AuthController(sessions, accounts),
                new AccountRiskController(risk, null),
                new PeerAuthorizationController(sessions))
                .setControllerAdvice(new ApiExceptionHandler())
                .defaultResponseCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8)
                .addMappedInterceptors(new String[]{"/api/quant/**"}, new AuthInterceptor(sessions)).build();
    }

    @Test void gatewayProofRequiresValidParentAndNeverGrantsAdminToOrdinaryAccount() throws Exception {
        var demo = service(TradingMode.DEMO, 7);
        var primary = "Bearer " + login(demo);
        var entry = api(demo);
        var live = api(service(TradingMode.LIVE, 7));
        entry.perform(get("/_quant_link")).andExpect(status().isUnauthorized());
        entry.perform(get("/_quant_link").header("Authorization", primary)).andExpect(status().isUnauthorized());
        entry.perform(post("/api/quant/auth/peer-session")).andExpect(status().isUnauthorized());
        var issued = entry.perform(post("/api/quant/auth/peer-session").header("Authorization", primary))
                .andExpect(status().isOk()).andExpect(jsonPath("$.authenticated").value(true)).andReturn();
        var delegated = "Bearer " + new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(issued.getResponse().getContentAsString()).get("token").asText();
        var check = entry.perform(get("/_quant_link").header("Authorization", delegated))
                .andExpect(status().isNoContent()).andExpect(header().exists(TerminalLinks.HEADER)).andReturn();
        String proof = check.getResponse().getHeader(TerminalLinks.HEADER);
        live.perform(get("/api/quant/auth/session").header("Authorization", delegated)
                        .header(TerminalLinks.HEADER, proof)).andExpect(jsonPath("$.username").value("owner"));
        live.perform(get("/api/quant/auth/users").header("Authorization", delegated))
                .andExpect(status().isUnauthorized());
        when(repository.findByUsername("owner")).thenReturn(Optional.of(user));
        live.perform(get("/api/quant/auth/users").header("Authorization", delegated)
                        .header(TerminalLinks.HEADER, proof)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("只有管理员可以执行该操作"));
        verify(repository, never()).findAllByOrderByCreatedAtAsc();
        live.perform(post("/api/quant/risk/kill-switch").param("enabled","false")
                        .header("Authorization", delegated).header(TerminalLinks.HEADER, proof))
                .andExpect(status().isForbidden());
        verifyNoInteractions(risk);
        entry.perform(post("/api/quant/auth/logout").header("Authorization", primary))
                .andExpect(status().isOk());
        entry.perform(get("/_quant_link").header("Authorization", delegated))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(TerminalLinks.HEADER));
        live.perform(get("/api/quant/auth/session").header("Authorization", delegated))
                .andExpect(jsonPath("$.authenticated").value(false));
    }
}

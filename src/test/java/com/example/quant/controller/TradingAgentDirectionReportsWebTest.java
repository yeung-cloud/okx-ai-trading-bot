package com.example.quant.controller;

import com.example.quant.agent.platform.DirectionSignalAuditService;
import com.example.quant.auth.AuthSessionService;
import com.example.quant.news.NewsDirectionGuard;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(TradingAgentController.DirectionReports.class)
class TradingAgentDirectionReportsWebTest {
    @Autowired MockMvc mvc;
    @MockBean org.springframework.jdbc.core.JdbcTemplate environmentStorage;
    @MockBean AuthSessionService auth;
    @MockBean DirectionSignalAuditService audit;
    @MockBean NewsDirectionGuard news;

    @Test void bothEndpointsRequireExistingAuthentication() throws Exception {
        for (String path : List.of("direction-audit/stats", "news/status")) {
            mvc.perform(get("/api/trading-agents/" + path)).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(audit, news);
    }

    @Test void statsUsesSessionOwnerAndFilters() throws Exception {
        when(auth.currentUsername("token")).thenReturn(Optional.of("alice"));
        mvc.perform(get("/api/trading-agents/direction-audit/stats")
                        .header("Authorization", "Bearer token").param("hours", "48").param("symbol","ETH-USDT-SWAP"))
                .andExpect(status().isOk());
        verify(audit).stats("alice", 48, "ETH-USDT-SWAP");
    }

    @Test void statusIncludesSourcesAndMacroWindow() throws Exception {
        when(auth.currentUsername("token")).thenReturn(Optional.of("alice"));
        when(news.status(isNull(), any())).thenReturn(new NewsDirectionGuard.Status(false, null, List.of(),
                Map.of("OKX","OK")));
        mvc.perform(get("/api/trading-agents/news/status").header("Authorization", "Bearer token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sources.OKX").value("OK"))
                .andExpect(jsonPath("$.macroWindow").value(false));
    }
}

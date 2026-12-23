package com.example.quant.controller;

import com.example.quant.agent.journal.DecisionJournal;
import com.example.quant.agent.journal.FillJournalRelay;
import com.example.quant.auth.AuthSessionService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionSpan;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.TimingStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DirtiesContext
@WebMvcTest(TimingController.class)
@Import({TimingControllerWebTest.Beans.class, ExecutionPulse.class, ExecutionTelemetry.class, TimingStore.class,
        DecisionJournal.class, FillJournalRelay.class})
class TimingControllerWebTest {
    private static final String URL = "/api/quant/research/latency";
    @Autowired MockMvc mvc;
    @Autowired ExecutionPulse pulse;
    @Autowired ObjectMapper json;
    @MockBean AuthSessionService sessions;
    @MockBean TerminalController terminal;
    @Autowired Measurements db;
    @Autowired FillJournalRelay relay;

    static class Measurements extends JdbcTemplate {
        final java.util.concurrent.atomic.AtomicInteger queryFailures = new java.util.concurrent.atomic.AtomicInteger();
        int journalReads;
        int fillReads;
        Measurements(DriverManagerDataSource ds) { super(ds); }
        @Override public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
            if (sql.contains("FROM quant_decision_event")) journalReads++;
            if (sql.contains("FROM trade_fill")) fillReads++;
            try {
                return super.query(sql,mapper,args);
            } catch (org.springframework.dao.DataAccessException failure) {
                queryFailures.incrementAndGet();
                throw failure;
            }
        }
    }

    @Test void reportsDrillsAlongsideVenueResultsWithoutPoolingTheirSamplesOrCounts() throws Exception {
        authorize("SourceCheck");
        try (var scope = pulse.begin(null,"SourceCheck",1L,"BTC-USDT-SWAP",false)) {
            ExecutionSpan.paper();
            ExecutionSpan.signal("drill","BTC-USDT-SWAP",Instant.now(),null,null);
            ExecutionSpan.stage("strategy",800_000_000L);
            pulse.count("api_timeout");
            ExecutionSpan.finish("REJECTED","ENTRY_EXISTING_POSITION");
        }
        try (var scope = pulse.begin(null,"SourceCheck",2L,"BTC-USDT-SWAP",false)) {
            ExecutionSpan.signal("observed","BTC-USDT-SWAP",Instant.now(),null,null);
            ExecutionSpan.stage("strategy",3_000_000L);
            ExecutionSpan.finish("SCREENED","SKIP_OVEREXTENDED");
        }
        mvc.perform(get(URL).header("Authorization","Bearer fixture").header("X-Quant-Environment","DEMO"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.traces.length()").value(2))
                .andExpect(jsonPath("$.venue").value("DEMO"))
                .andExpect(jsonPath("$.source").value("DEMO"))
                .andExpect(jsonPath("$.phases.strategy.count").value(1))
                .andExpect(jsonPath("$.phases.strategy.p95").value(3.0))
                .andExpect(jsonPath("$.counters.risk_rejected").value(0))
                .andExpect(jsonPath("$.counters.timeout").value(0))
                .andExpect(jsonPath("$.counters.single_market_screen").value(1))
                .andExpect(jsonPath("$.simulation.phases.strategy.count").value(1))
                .andExpect(jsonPath("$.simulation.phases.strategy.p95").value(800.0))
                .andExpect(jsonPath("$.simulation.counters.timeout").value(1))
                .andExpect(jsonPath("$.simulation.counters.risk_rejected").value(1))
                .andExpect(jsonPath("$.simulation.counters.single_market_screen").doesNotExist());
    }
    @Test void backgroundFillDeliveryCanReadTheSameSchemaAsTheLatencyPage() {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(relay, "drain");
        assertThat(db.queryFailures.get()).isZero();
    }

    @TestConfiguration
    static class Beans {
        @Bean @Primary TradingProperties mode() { return new TradingProperties(TradingMode.DEMO,true,60,false); }

        @Bean org.springframework.jdbc.datasource.DataSourceTransactionManager tx(Measurements db) {
            return new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource());
        }

        @Bean Measurements data() {
            var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            // The real relay can be scheduled while this WebMvc context is alive.
            // It reads additional ledger columns when it checks for pending receipts.
            Flyway.configure().dataSource(ds).load().migrate();
            var db = new Measurements(ds);
            db.update("INSERT INTO quant_terminal_environment(slot,exchange_mode) VALUES(1,'DEMO')");
            return db;
        }
    }

    private void authorize(String owner) {
        when(sessions.currentUsername("fixture")).thenReturn(Optional.of(owner));
        when(terminal.status()).thenAnswer(call -> {
            assertThat(AuthUserContext.currentUsername()).contains(owner);
            return new TerminalController.Status(owner, TradingMode.DEMO, true, true, "READY", 2, 1, 0,
                    List.of("PROTECTION_UNVERIFIED"));
        });
    }

    @Test void requiresAuthenticatedOwnerAndMatchingTerminalEvenForReadOnlyRequests() throws Exception {
        int before = db.journalReads + db.fillReads;
        mvc.perform(get(URL)).andExpect(status().isUnauthorized());
        authorize("Alice");
        mvc.perform(get(URL).header("Authorization","Bearer fixture").header("X-Quant-Environment","LIVE"))
                .andExpect(status().isConflict());
        mvc.perform(get(URL).header("Authorization","Bearer fixture").param("decisionId","x".repeat(129)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(terminal);
        assertThat(db.journalReads + db.fillReads).isEqualTo(before);
    }

    private void row(String stage,String orderId,String level) throws Exception {
        db.update("INSERT INTO quant_decision_event(owner_name,venue,decision_id,inst_id,stage,rule_version,observed_at,facts)"
                        + " VALUES('Alice','DEMO','intent','BTC-USDT-SWAP',?,'v1',CURRENT_TIMESTAMP,?)",
                stage,json.writeValueAsString(Map.of("exchangeOrderId",orderId,"level",level)));
    }

    @Test void sameReceiptTwiceIsNotADuplicateOrderAndExitLegsAreNotEntries() throws Exception {
        authorize("Alice");
        try (var scope = pulse.begin(null,"Alice",1L,"BTC-USDT-SWAP",false)) {
            ExecutionSpan.signal("intent","BTC-USDT-SWAP",Instant.now(),Instant.now().plusSeconds(1),2.0);
            ExecutionSpan.riskStart();
            ExecutionSpan.riskEnd();
            ExecutionSpan.committed(500_000);
            ExecutionSpan.approved();
            ExecutionSpan.submitted();
            ExecutionSpan.finish("ACK",null);
        }
        var reads = db.journalReads;
        row("ACK","1","ENTRY");
        row("ACK","1","ENTRY");
        row("FILL","3","STOP_LOSS");
        row("FILL","1","ENTRY");
        mvc.perform(get(URL).header("Authorization","Bearer fixture").param("decisionId","intent"))
                .andExpect(status().isOk()).andExpect(header().string("X-Quant-Environment","DEMO"))
                .andExpect(jsonPath("$.protection").value("DEGRADED"))
                .andExpect(jsonPath("$.traces.length()").value(1))
                .andExpect(jsonPath("$.traces[0].timestamps.riskApprovedAt").exists())
                .andExpect(jsonPath("$.phases.commit.p95").value(0.5))
                .andExpect(jsonPath("$.counters.duplicate_orders").value(0))
                .andExpect(jsonPath("$.counters.missed_schedule").doesNotExist());
        row("ACK","2","ENTRY");
        mvc.perform(get(URL).header("Authorization","Bearer fixture").param("decisionId","intent"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counters.duplicate_orders").value(1));
        db.update("INSERT INTO trade_order(user_name,exchange_mode,fill_facts_pending,order_role,inst_id,side,ord_type,td_mode,status)"
                + " VALUES('Alice','DEMO',TRUE,'ENTRY','BTC-USDT-SWAP','buy','market','isolated','FILLED')");
        mvc.perform(get(URL).header("Authorization","Bearer fixture").param("decisionId","intent"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counters.duplicate_orders").doesNotExist());
        reset(terminal);
        authorize("alice");
        mvc.perform(get(URL).header("Authorization","Bearer fixture").param("decisionId","intent"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.traces.length()").value(0))
                .andExpect(jsonPath("$.phases.commit").doesNotExist())
                .andExpect(jsonPath("$.counters.duplicate_orders").doesNotExist());
        assertThat(db.journalReads - reads).isEqualTo(2);
    }
}

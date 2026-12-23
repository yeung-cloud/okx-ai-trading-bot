package com.example.quant.research;

import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.journal.*;
import com.example.quant.auth.AuthInterceptor;
import com.example.quant.auth.AuthSessionService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.*;
import com.example.quant.controller.QuantResearchController;
import com.example.quant.crypto.scout.MarketScout;
import com.example.quant.ledger.TradeFillLedgerService;
import com.example.quant.ledger.TradeFillRepository;
import com.example.quant.okxtrade.OkxCurrentOrderService;
import com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient;
import com.example.quant.replay.MarketCandle1mRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real Flyway, JPA, transaction manager, journal, report reader and MVC on isolated in-memory H2. */
// Commit/restart fixtures use fixed agent IDs. Keep them out of the rollback-only JPA slices.
@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:journal_research;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class QuantResearchIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager tx;
    @Autowired MarketCandle1mRepository candles;
    @Autowired TradeFillRepository fills;
    @Autowired com.example.quant.agent.platform.SingleSymbolTradeRecordRepository fixedTrades;
    final TradingProperties settings = new TradingProperties(TradingMode.DEMO, true, 60, false);
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final String owner = "journal-" + UUID.randomUUID();
    final String symbol = "ETH-USDT-SWAP";
    final String id = "C" + UUID.randomUUID().toString().substring(0,24);
    private DecisionJournal journal;
    private FillJournalRelay relay;
    private MarketScout scout;
    private MockMvc mvc;

    @BeforeEach void start() {
        var sessions = mock(AuthSessionService.class);
        when(sessions.currentUsername("demo-session")).thenReturn(Optional.of(owner));
        when(sessions.currentUsername("second-session")).thenReturn(Optional.of("someone-else"));
        journal = new DecisionJournal(db,tx,json,settings);
        relay = new FillJournalRelay(db,journal,settings);
        var reports = new ResearchStore(db,settings,json);
        var review = new DecisionReview(journal,candles,reports,relay);
        scout = new MarketScout(db,settings,json,mock(OkxRealtimeMarketWebSocketClient.class));
        mvc = MockMvcBuilders.standaloneSetup(new QuantResearchController(journal,scout,review,reports))
                .addInterceptors(new TerminalEnvironment(settings,true,db),new AuthInterceptor(sessions)).build();
        AuthUserContext.runAs(owner, () -> {
            journal.prepare(id, symbol, "LONG", 4L, "scan-1", Map.of("price","100"));
            journal.authorize(Map.of("instId",symbol,"side","buy","clOrdId",id), Map.of("price","100",
                    "estimatedLoss",1,"size",2,"pendingId","pending"));
        });
    }

    @AfterEach void stop() {
        AuthUserContext.clear();
        relay.close();
        scout.close();
        ReflectionTestUtils.invokeMethod(journal,"shutdown");
    }

    private MockHttpServletRequestBuilder request(String action) {
        return get("/api/quant/research/" + action).header("Authorization","Bearer demo-session")
                .header(TerminalEnvironment.HEADER,"DEMO");
    }

    @Test void journalSearchReportJoinAndPaginationRespectBothScopesAndHttpGuards() throws Exception {
        mvc.perform(get("/api/quant/research/decisions")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/quant/research/replay").param("decisionId",id)
                .header(TerminalEnvironment.HEADER,"LIVE").header("Authorization","Bearer demo-session"))
                .andExpect(status().isConflict());
        mvc.perform(request("radar")).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(request("decisions").param("symbol","x".repeat(65))).andExpect(status().isBadRequest());
        var first = AuthUserContext.callAs(owner, () -> journal.timeline(id,10).get(1));
        db.update("""
                INSERT INTO quant_research_report (owner_name, venue, event_id, generated_at, finished, payload)
                VALUES(?, 'DEMO', ?, ?, TRUE, ?)
                """, owner, first.id(), Timestamp.from(Instant.now()), "{\"quality\":\"PARTIAL\"}");
        var page = mvc.perform(request("decisions").param("decisionId",id).param("limit","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.events[0].stage").value("AUTHORIZED"))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(request("decisions").param("decisionId",id).param("limit","1")
                .param("before",json.readTree(page).path("before").asText()))
                .andExpect(jsonPath("$.events[0].stage").value("PREPARED"))
                .andExpect(jsonPath("$.reports['" + first.id() + "'].quality").value("PARTIAL"));
        mvc.perform(get("/api/quant/research/replay").param("decisionId",id).header("Authorization","Bearer second-session"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.events").isEmpty()).andExpect(jsonPath("$.reports").isEmpty());
        var other = new DecisionJournal(db,tx,json,new TradingProperties(TradingMode.LIVE,true,60,false));
        other.observe(owner,id,"elsewhere",4L,symbol,"SHORT","REJECTED",null,BigDecimal.ONE,Map.of());
        mvc.perform(request("replay").param("decisionId",id)).andExpect(jsonPath("$.events.length()").value(2));
        assertThat(AuthUserContext.currentUsername()).isEmpty();
    }

    private void writeFill(String trade, int price) {
        var service = new TradeFillLedgerService(fills);
        ReflectionTestUtils.setField(service,"exchangeMode","DEMO");
        var order = new TradeOrderEntity();
        order.setOrderRole("ENTRY");
        order.setInstId(symbol);
        order.setClOrdId(id);
        order.setOkxOrdId("exchange1");
        order.setUserName(owner);
        order.setPendingOrderId("pending");
        order.setExchangeMode("DEMO");
        service.record(order,new OkxCurrentOrderService.Fill(trade,"buy","long",BigDecimal.valueOf(price),BigDecimal.ONE,
                new BigDecimal("-0.02"),"USDT",BigDecimal.ZERO, Instant.now()));
    }

    private void drain(FillJournalRelay sender) { ReflectionTestUtils.invokeMethod(sender,"drain"); }

    @Test void deliverySurvivesTemporaryWriteFailureRollbackDuplicateAndRestart() throws Exception {
        new TransactionTemplate(tx).executeWithoutResult(t -> { writeFill("rolled-back", 120); t.setRollbackOnly(); });
        assertThat(AuthUserContext.callAs(owner, relay::pending)).isFalse();
        writeFill("partial-1",101);
        drain(relay);
        writeFill("partial-2",103);
        var failing = new JdbcTemplate() {
            @Override public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rows, Object... args) {
                throw new IllegalStateException("journal unavailable");
            }
        };
        try (var outage = new FillJournalRelay(db, new DecisionJournal(failing,tx,json,settings),settings)) {
            drain(outage);
        }
        assertThat(AuthUserContext.callAs(owner, relay::pending)).isTrue();
        assertThat(AuthUserContext.callAs("another", relay::pending)).isFalse();
        mvc.perform(request("analytics")).andExpect(jsonPath("$.fillsPending").value(true))
                .andExpect(jsonPath("$.executions").isEmpty());
        mvc.perform(request("replay").param("decisionId",id)).andExpect(jsonPath("$.fillsPending").value(true))
                .andExpect(jsonPath("$.executions").isEmpty());
        try (var restarted = new FillJournalRelay(db,journal,settings)) {
            drain(restarted);
            // Simulate lost marker acknowledgement after the journal transaction committed.
            db.update("UPDATE trade_fill SET journal_pending=TRUE WHERE user_name=? AND exchange_mode='DEMO'", owner);
            drain(restarted);
        }
        assertThat(AuthUserContext.callAs(owner, relay::pending)).isFalse();
        mvc.perform(request("analytics")).andExpect(jsonPath("$.fillsPending").value(false))
                .andExpect(jsonPath("$.executions[0].fills").value(2))
                .andExpect(jsonPath("$.executions[0].vwap").value(102))
                .andExpect(jsonPath("$.executions[0].adverseBps").value(200));
        mvc.perform(request("replay").param("decisionId",id)).andExpect(jsonPath("$.events.length()").value(4));
    }

    @Test void receiptAndSettlementDeliveryResumeAfterAnUnavailableJournalAndADuplicateCommit() {
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var position = new DecisionJournal.Position(owner,"DEMO",id,"scan-1",4L,symbol,"LONG","POSITION_OPEN",
                now,BigDecimal.valueOf(101),Map.of("size",new BigDecimal("1.234567891234")));
        var exit = new DecisionJournal.Settlement(owner,"DEMO","pending",symbol,now,
                new BigDecimal("1.99"),BigDecimal.valueOf(102),new BigDecimal("0.03"),BigDecimal.ZERO);
        db.update("""
                INSERT INTO single_symbol_trade_record(agent_id,user_name,symbol,direction,order_id,margin_usdt,
                  leverage,contract_size,entry_price,status,opened_at,exchange_mode,entry_client_id,journal_open_mode,journal_open)
                VALUES(4,?,?,'LONG','open',100,2,1,100,'OPEN',?,'DEMO',?,'DEMO',?)
                """,owner,symbol,Timestamp.from(now),id,journal.encode(position));
        db.update("""
                INSERT INTO close_position_record(user_name,inst_id,pending_order_id,status,source,created_at,updated_at,
                    exchange_mode,journal_exit_mode,journal_exit)
                VALUES(?,?,'pending','CLOSED','AUTO',?,?,'DEMO','DEMO',?)
                """,owner,symbol,Timestamp.from(now),Timestamp.from(now),journal.encode(exit));

        var broken = new JdbcTemplate() {
            @Override public int update(String sql, Object... args) { throw new IllegalStateException("journal unavailable"); }
            @Override public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rows, Object... args) {
                throw new IllegalStateException("journal unavailable");
            }
        };
        try (var outage = new FillJournalRelay(db, new DecisionJournal(broken,tx,json,settings),settings)) {
            drain(outage);
        }
        assertThat(AuthUserContext.callAs(owner,relay::pending)).isTrue();
        assertThat(AuthUserContext.callAs("someone-else",relay::pending)).isFalse();
        journal.settle(exit); // Crash after a successful publication and before acknowledging delivery.
        drain(relay);
        drain(relay);
        assertThat(AuthUserContext.callAs(owner,relay::pending)).isFalse();
        var history = AuthUserContext.callAs(owner,()->journal.timeline(id,10));
        assertThat(history).extracting(DecisionJournal.Event::stage).containsExactlyInAnyOrder(
                "PREPARED","AUTHORIZED","EXIT","POSITION_OPEN");
        var opened = history.stream().filter(e->e.stage().equals("POSITION_OPEN")).findFirst().orElseThrow();
        assertThat(opened.at()).isEqualTo(now);
        assertThat(opened.facts().path("size").decimalValue()).isEqualByComparingTo("1.234567891234");
    }

    @Test void confirmedSingleTargetAndUnconfirmedFallbackAreDistinguishableOnTheOtherTerminal() {
        for (var protection : List.of("SINGLE_TARGET_PROTECTED","POST_ONLY_FALLBACK","RECONCILIATION_PENDING","RUNNER_PROTECTED")) {
            db.update("""
                    INSERT INTO single_symbol_trade_record(agent_id,user_name,symbol,direction,order_id,margin_usdt,
                        leverage,contract_size,entry_price,status,opened_at,exchange_mode,protection_status)
                    VALUES(4,?,?,'LONG',?,100,2,1,100,'OPEN',?,'DEMO',?)
                    """,owner,symbol,protection+id,Timestamp.from(Instant.now()),protection);
        }
        assertThat(fixedTrades.countOpenPositions(owner,"DEMO")).isEqualTo(4);
        assertThat(fixedTrades.countProtectionUnverified(owner,"DEMO")).isEqualTo(2);
        assertThat(fixedTrades.countProtectionUnverified(owner,"LIVE")).isZero();
    }

    @Test void fixedSymbolWorkerReadsConfirmedPartialExitsByOriginalClientAndExactVenue() {
        db.update("""
                INSERT INTO single_symbol_trade_record(agent_id,user_name,symbol,direction,order_id,margin_usdt,
                    leverage,contract_size,entry_price,status,opened_at,exchange_mode,entry_client_id)
                VALUES(4,?,?,'LONG','ord',100,2,1,100,'OPEN',?,'DEMO',?)
                """,owner,symbol,Timestamp.from(Instant.now()),id);
        db.update("""
                INSERT INTO single_symbol_execution_fill(trade_record_id,level_code,order_id,exchange_trade_id,side,price,
                    size,signed_fee,fee_currency,executed_at,reference_price,journal_pending)
                SELECT id,'TP1','order-2','split','sell',103,0.4,-0.01,'USDT',?,104,TRUE
                FROM single_symbol_trade_record WHERE user_name=? AND entry_client_id=?
                """, Timestamp.from(Instant.now()),owner,id);
        try (var wrong = new FillJournalRelay(db, journal, new TradingProperties(TradingMode.LIVE,true,60,false))) {
            drain(wrong);
        }
        assertThat(AuthUserContext.callAs(owner, relay::pending)).isTrue();
        drain(relay);
        var events = AuthUserContext.callAs(owner, () -> journal.timeline(id,10));
        assertThat(events).hasSize(3);
        assertThat(events.get(0).facts().path("expectedPrice").asInt()).isEqualTo(104);
        assertThat(events.get(0).facts().path("adverseBps").asDouble()).isPositive();
    }
}

package com.example.quant.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.*;

class TerminalEnvironmentTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:terminal_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));

    private TerminalEnvironment terminal(TradingMode mode, boolean paired) {
        return new TerminalEnvironment(new TradingProperties(mode, true, 60, false), paired, db);
    }

    @Test void pairedBackendCannotBootInTheOtherEnvironmentEvenAfterRestart() {
        db.execute("CREATE TABLE quant_terminal_environment (slot INT PRIMARY KEY, exchange_mode VARCHAR(12) NOT NULL)");
        var demo = terminal(TradingMode.DEMO, true);
        demo.verifyStorage();
        terminal(TradingMode.DEMO, true).verifyStorage();
        assertThatThrownBy(() -> terminal(TradingMode.LIVE, true).verifyStorage())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ENVIRONMENT_MISMATCH");
        assertThatThrownBy(() -> terminal(TradingMode.LIVE, false).verifyStorage())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> terminal(TradingMode.DISABLED, false).verifyStorage())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ENVIRONMENT_MISMATCH");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_terminal_environment", Integer.class)).isOne();
    }

    private void oldStorage() {
        db.execute("CREATE TABLE quant_terminal_environment (slot INT PRIMARY KEY, exchange_mode VARCHAR(12) NOT NULL)");
        db.execute("CREATE TABLE trade_order(id INT PRIMARY KEY, exchange_mode VARCHAR(16))");
        db.execute("CREATE TABLE quant_okx_credential (id INT PRIMARY KEY, active BOOLEAN)");
        db.execute("CREATE TABLE single_symbol_trade_record (order_id VARCHAR(64), exchange_mode VARCHAR(16))");
    }

    @Test void anUnpairedExistingEngineCannotBeReusedOrRebranded() {
        oldStorage();
        db.update("INSERT INTO single_symbol_trade_record VALUES ('PAPER-test',null)");
        db.update("INSERT INTO trade_order VALUES (1, 'DEMO')");
        db.update("INSERT INTO quant_okx_credential VALUES (1, true)");
        assertThatThrownBy(() -> terminal(TradingMode.LIVE, true).verifyStorage())
                .hasMessageContaining("ENVIRONMENT_MISMATCH");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_terminal_environment", Integer.class)).isZero();
        terminal(TradingMode.DEMO,false).verifyStorage();
        assertThat(db.queryForObject("SELECT exchange_mode FROM quant_terminal_environment", String.class)).isEqualTo("DEMO");
        assertThatThrownBy(() -> terminal(TradingMode.LIVE,true).verifyStorage()).hasMessageContaining("ENVIRONMENT_MISMATCH");
        terminal(TradingMode.DEMO,true).verifyStorage();
    }

    @Test void noImplicitAdoptionOfAmbiguousCredentialsOrUnscopedHistory() {
        oldStorage();
        db.update("INSERT INTO quant_okx_credential VALUES (1, true)");
        assertThatThrownBy(() -> terminal(TradingMode.LIVE,true).verifyStorage()).hasMessageContaining("UNVERIFIED");
        db.update("INSERT INTO trade_order VALUES (1,'UNKNOWN')");
        db.update("INSERT INTO single_symbol_trade_record VALUES ('OLD',null)");
        assertThatThrownBy(() -> terminal(TradingMode.DEMO,false).verifyStorage()).hasMessageContaining("UNVERIFIED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_terminal_environment", Integer.class)).isZero();
        var declared = terminal(TradingMode.DEMO, true);
        org.springframework.test.util.ReflectionTestUtils.setField(declared, "legacyMode", "DEMO");
        declared.verifyStorage();
        assertThat(db.queryForObject("SELECT exchange_mode FROM trade_order",String.class)).isEqualTo("UNKNOWN");
    }

    @Test void aDeclarationCanNeverOverrideMixedOrOppositeEvidence() {
        oldStorage();
        db.update("INSERT INTO trade_order VALUES (1, 'DEMO')");
        db.update("INSERT INTO single_symbol_trade_record VALUES ('OKX1', 'LIVE')");
        var declared = terminal(TradingMode.DEMO, true);
        org.springframework.test.util.ReflectionTestUtils.setField(declared, "legacyMode", "DEMO");
        assertThatThrownBy(declared::verifyStorage).hasMessageContaining("ENVIRONMENT_MISMATCH");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_terminal_environment", Integer.class)).isZero();
    }

    @Test void concurrentStartsCanOnlyClaimOneExchange() throws Exception {
        oldStorage();
        var start = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var attempts = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (var mode : new TradingMode[]{TradingMode.DEMO, TradingMode.LIVE}) {
                attempts.add(pool.submit(() -> {
                    start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        terminal(mode,true).verifyStorage();
                        return mode.name();
                    } catch (IllegalStateException ex) {
                        assertThat(ex).hasMessageContaining("ENVIRONMENT_MISMATCH");
                        return "REFUSED";
                    }
                }));
            }
            var outcomes = new java.util.ArrayList<String>();
            for (var attempt : attempts) outcomes.add(attempt.get(8, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(outcomes).containsExactlyInAnyOrder("REFUSED",
                    db.queryForObject("SELECT exchange_mode FROM quant_terminal_environment",String.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void staleLiveOrderCannotRunOnDemoOrViceVersa() {
        for (var mode : new TradingMode[]{TradingMode.DEMO, TradingMode.LIVE}) {
            var guard = terminal(mode, true);
            for (String header : new String[]{null, "UNKNOWN", "DEMO", "LIVE"}) {
                var req = new MockHttpServletRequest("POST", "/api/quant/orders/1/confirm");
                if (header != null) req.addHeader("X-Quant-Environment", header);
                var res = new MockHttpServletResponse();
                assertThat(guard.preHandle(req, res, new Object())).isEqualTo(mode.name().equals(header));
                assertThat(res.getStatus()).isEqualTo(mode.name().equals(header) ? 200 : 409);
            }
        }
    }
}

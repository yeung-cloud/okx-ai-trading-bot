package com.example.quant.config;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Collections;

/** Header is an assertion, never a source of authority. Each engine keeps its original mode. */
@Component
@DependsOnDatabaseInitialization
public class TerminalEnvironment implements HandlerInterceptor {
    public static final String HEADER = "X-Quant-Environment";
    private final TradingMode mode;
    private final boolean paired;
    private final JdbcTemplate db;
    // A one-time operator declaration is required only for previously unscoped accounts.
    @Value("${quant.terminal.legacy-mode:}")
    private String legacyMode = "";

    @Autowired(required = false)
    void prepareLocal(LocalTerminalSchema schema) {
        schema.install(db);
    }

    public TerminalEnvironment(TradingProperties settings, @Value("${quant.terminal.paired:false}") boolean paired,
                               JdbcTemplate db) {
        this.mode = settings.mode();
        this.paired = paired;
        this.db = db;
    }

    @PostConstruct
    void verifyStorage() {
        if (!mode.writesEnabled() && paired) throw new IllegalStateException("PAIRED_TERMINAL_REQUIRES_EXPLICIT_MODE");
        if (mode.writesEnabled() && storedMode() == null) {
            verifyLegacyScope();
            try {
                db.update("INSERT INTO quant_terminal_environment (slot, exchange_mode) VALUES (1, ?)", mode.name());
            } catch (DuplicateKeyException concurrentStart) {
                // The first instance claimed this schema. Read the winning mode below.
            }
        }
        String stored = storedMode();
        if ((mode.writesEnabled() || stored != null) && !mode.name().equals(stored)) {
            throw new IllegalStateException("TERMINAL_ENVIRONMENT_MISMATCH: use independent DEMO and LIVE databases");
        }
    }

    static Set<String> tables(Connection connection) throws SQLException {
        var found = new HashSet<String>();
        try (var rows = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%",
                new String[]{"TABLE", "BASE TABLE"})) {
            while (rows.next()) found.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
        }
        return found;
    }

    private void verifyLegacyScope() {
        var present = db.execute((ConnectionCallback<Set<String>>) TerminalEnvironment::tables);
        if (present == null || !present.contains("quant_terminal_environment"))
            throw new IllegalStateException("TERMINAL_SCHEMA_UNVERIFIED");
        boolean known = false;
        boolean ambiguous = false;
        // Fixed table names only. No credentials, order payloads or account identifiers are read.
        for (String table : List.of("trade_fill", "trade_order", "account_bill", "daily_risk_state",
                "daily_risk_entry_claim", "auto_trade_budget_reservation", "pending_order_state", "close_position_record",
                "account_ledger_sync_state", "exchange_position_state", "single_symbol_trade_record")) {
            if (!present.contains(table)) continue;
            String filter = table.equals("single_symbol_trade_record") ? " WHERE order_id IS NULL OR order_id NOT LIKE 'PAPER-%'" : "";
            for (String existing : db.queryForList("SELECT DISTINCT exchange_mode FROM " + table + filter, String.class)) {
                if (mode.name().equals(existing)) known = true;
                else if ("DEMO".equals(existing) || "LIVE".equals(existing))
                    throw new IllegalStateException("TERMINAL_ENVIRONMENT_MISMATCH: conflicting order history");
                else ambiguous = true;
            }
        }
        if (present.contains("quant_trading_agent")) {
            var archived = db.queryForList("SELECT DISTINCT archived_exchange_mode FROM quant_trading_agent "
                    + "WHERE archived_exchange_mode IS NOT NULL", String.class);
            for (String source : archived) {
                if (mode.name().equals(source)) known = true;
                else if ("DEMO".equals(source) || "LIVE".equals(source))
                    throw new IllegalStateException("TERMINAL_ENVIRONMENT_MISMATCH: conflicting agent archive");
            }
            if (!known && !db.queryForList("SELECT 1 FROM quant_trading_agent WHERE run_mode <> 'PAPER' AND "
                    + "(active_order_id IS NOT NULL OR pending_entry_json IS NOT NULL OR status='RUNNING') LIMIT 1",
                    Integer.class).isEmpty()) ambiguous = true;
        }
        if (!legacyMode.isBlank() && !mode.name().equals(legacyMode))
            throw new IllegalStateException("TERMINAL_ENVIRONMENT_MISMATCH: conflicting legacy declaration");
        boolean credentialsOnly = !known && present.contains("quant_okx_credential")
                && !db.queryForList("SELECT 1 FROM quant_okx_credential LIMIT 1", Integer.class).isEmpty();
        if ((ambiguous || credentialsOnly) && legacyMode.isBlank())
            throw new IllegalStateException("TERMINAL_ENVIRONMENT_UNVERIFIED: verify isolated legacy storage before declaring its original mode");
    }

    private String storedMode() {
        return db.query("SELECT exchange_mode FROM quant_terminal_environment WHERE slot = 1",
                rs -> rs.next() ? rs.getString(1) : null);
    }

    public TradingMode mode() { return mode; }
    public boolean paired() { return paired; }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equals(request.getMethod())) return true;
        response.setHeader(HEADER, mode.name());
        response.setHeader("Cache-Control", "no-store");
        var values = Collections.list(request.getHeaders(HEADER));
        boolean write = !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod());
        boolean login = "/api/quant/auth/login".equals(request.getRequestURI())
                || "/api/quant/auth/register".equals(request.getRequestURI())
                || request.getRequestURI().startsWith("/api/quant/auth/email/")
                || "/api/quant/auth/password/forgot-reset".equals(request.getRequestURI());
        if (values.isEmpty() ? paired && write && !login : values.size() != 1 || !mode.name().equals(values.get(0))) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            return false;
        }
        return true;
    }
}

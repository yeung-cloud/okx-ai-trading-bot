package com.example.quant.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class V84MigrationTest {
    @Test
    void avoidsDropConstraintSyntaxIntroducedInMySql8019() throws IOException {
        var migration = new ClassPathResource("db/migration/V84__exchange_scoped_entry_risk.sql");
        assertThat(migration.getContentAsString(StandardCharsets.UTF_8))
                .doesNotContainPattern("(?i)\\bDROP\\s+CONSTRAINT\\b");
    }

    @Test
    void scopesLegacyKeysByExchangeWithoutReclassifyingHistoricalRows() throws SQLException {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        // Keep the in-memory schema alive between Flyway connections only for this test.
        try (var keepAlive = source.getConnection()) {
            verifyKeyReplacement(source);
        }
    }

    private void verifyKeyReplacement(DriverManagerDataSource source) {
        var jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).target("83").load().migrate();

        // Exercise each close intent key independently, leaving the other nullable key unset.
        var rows = List.of(
                new Row("exchange_position_state", "user_name, inst_id, pos_side, ownership, reason, updated_at",
                        "'u', 'BTC', 'long', 'MANUAL', 'test', CURRENT_TIMESTAMP"),
                new Row("trade_fill", "user_name, inst_id, ord_id, trade_id, fill_time",
                        "'u', 'BTC', 'o', 't', CURRENT_TIMESTAMP"),
                new Row("account_bill", "user_name, bill_id, bill_type, bill_sub_type, category, bill_time",
                        "'u', 'b', '1', '1', 'test', CURRENT_TIMESTAMP"),
                new Row("daily_risk_state", "user_name, trade_day, starting_equity, updated_at",
                        "'u', '2026-01-01', 100, CURRENT_TIMESTAMP"),
                new Row("daily_risk_entry_claim", "user_name, trade_day, entry_key, claimed_at",
                        "'u', '2026-01-01', 'entry', CURRENT_TIMESTAMP"),
                new Row("trade_order", "cl_ord_id, order_role, inst_id, side, ord_type, td_mode, status",
                        "'order', 'OPEN', 'BTC', 'buy', 'limit', 'cross', 'NEW'"),
                new Row("close_position_record", "user_name, inst_id, status, source, close_cl_ord_id",
                        "'u', 'BTC', 'NEW', 'test', 'close'"),
                new Row("close_position_record", "user_name, inst_id, status, source, pending_order_id",
                        "'u', 'BTC', 'NEW', 'test', 'pending'"),
                new Row("account_ledger_sync_state", "user_name, status", "'u', 'NEW'"));

        for (Row row : rows) {
            jdbc.update(row.legacyInsert());
            assertThatThrownBy(() -> jdbc.update(row.legacyInsert())).as(row.table())
                    .isInstanceOf(DuplicateKeyException.class);
        }

        var migration = Flyway.configure().dataSource(source).target("84").load();
        assertThat(migration.migrate().migrationsExecuted).isOne();
        for (Row row : rows) {
            assertThatThrownBy(() -> jdbc.update(row.scopedInsert(), "UNKNOWN")).as(row.table())
                    .isInstanceOf(DuplicateKeyException.class);
            for (String mode : List.of("DEMO", "LIVE")) {
                assertThat(jdbc.update(row.scopedInsert(), mode)).as(row.table()).isOne();
                assertThatThrownBy(() -> jdbc.update(row.scopedInsert(), mode)).as(row.table())
                        .isInstanceOf(DuplicateKeyException.class);
            }
        }
    }

    private record Row(String table, String columns, String values) {
        String legacyInsert() {
            return "INSERT INTO " + table + " (" + columns + ") VALUES (" + values + ")";
        }

        String scopedInsert() {
            return "INSERT INTO " + table + " (" + columns + ", exchange_mode) VALUES (" + values + ", ?)";
        }
    }
}

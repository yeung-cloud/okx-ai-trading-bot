package com.example.quant.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.*;

/** Reproduce the local Hibernate-update path on a disposable, in-memory schema only. */
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:terminal_local;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa",
        "spring.datasource.password=", "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=update",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles({"local", "test"})
@Import({TerminalEnvironment.class, LocalTerminalSchema.class})
class LocalTerminalSchemaTest {
    @Autowired JdbcTemplate db;
    @Autowired LocalTerminalSchema schema;

    @Test void hibernateAndJournalTablesCoexistAfterRestart() {
        assertThat(db.queryForObject("SELECT DATABASE()",String.class)).isEqualToIgnoringCase("terminal_local");
        var demo = new TerminalEnvironment(new TradingProperties(TradingMode.DEMO,true,60,false), true, db);
        demo.verifyStorage();
        schema.install(db);
        assertThat(db.queryForObject("SELECT exchange_mode FROM quant_terminal_environment",String.class)).isEqualTo("DEMO");
        for (String table : new String[]{"quant_scout_snapshot","quant_decision_event","quant_research_report",
                "quant_shadow_journal","quant_execution_timing","quant_scan_delivery"})
            assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table,Integer.class)).isZero();
        db.queryForList("SELECT protection_trigger_price FROM trade_order");
        db.queryForList("SELECT journal_pending,journal_role,journal_reference,exchange_fill_time FROM trade_fill");
        db.queryForList("SELECT journal_pending FROM single_symbol_execution_fill");
        demo.verifyStorage();
    }
}

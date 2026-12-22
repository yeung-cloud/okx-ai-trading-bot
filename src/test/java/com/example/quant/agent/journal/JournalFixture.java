package com.example.quant.agent.journal;

import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

public final class JournalFixture {
    private JournalFixture() {}
    public static DecisionJournal create() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:journal_" + UUID.randomUUID() + ";MODE=MySQL;IGNORECASE=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
        return new DecisionJournal(new JdbcTemplate(source), new DataSourceTransactionManager(source),
                new ObjectMapper().findAndRegisterModules(), new TradingProperties(TradingMode.DEMO, true, 60, false));
    }
}

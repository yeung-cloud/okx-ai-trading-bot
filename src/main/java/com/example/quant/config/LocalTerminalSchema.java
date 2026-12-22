package com.example.quant.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

/** Local H2 uses Hibernate update. These JDBC-only tables have no entity to generate them. */
@Component
@Profile("local")
@DependsOn("entityManagerFactory")
@ConditionalOnProperty(name = "spring.flyway.enabled", havingValue = "false")
class LocalTerminalSchema {
    void install(JdbcTemplate db) {
        db.execute((ConnectionCallback<Void>) connection -> {
            if (!"H2".equals(connection.getMetaData().getDatabaseProductName()))
                throw new IllegalStateException("LOCAL_TERMINAL_SCHEMA_REQUIRES_H2");
            var tables = TerminalEnvironment.tables(connection);
            var ddl = java.util.Map.of(
                    "quant_terminal_environment", "V86__terminal_environment",
                    "quant_decision_event", "V87__decision_journal",
                    "quant_scout_snapshot", "V88__scout_snapshot",
                    "quant_research_report", "V89__research_report",
                    "quant_shadow_journal", "V94__shadow_journal",
                    "quant_execution_timing", "V95__execution_timing",
                    "quant_scan_delivery", "V97__scan_research_delivery");
            for (var script : ddl.entrySet()) {
                if (!tables.contains(script.getKey())) {
                    var sql = new ClassPathResource("db/migration/" + script.getValue() + ".sql");
                    new ResourceDatabasePopulator(sql).populate(connection);
                }
            }
            return null;
        });
    }
}

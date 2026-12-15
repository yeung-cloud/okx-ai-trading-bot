package com.example.quant.fund;

import static org.junit.jupiter.api.Assertions.*;

import com.example.quant.auth.AuthUserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:fund_journal;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class FundJournalTest {
    @Autowired FundJournalRepository repository;
    @Autowired JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private FundService service;
    private FundController controller;

    @BeforeEach
    void setup() {
        service = new FundService(repository, mapper);
        controller = new FundController(service, mapper);
        AuthUserContext.setCurrentUsername("fund-test-a");
    }

    @AfterEach
    void clearUser() {
        AuthUserContext.clear();
    }

    @Test
    void snapshotsAreOwnerScopedVersionedAndResearchOnly() throws Exception {
        var first = controller.config();
        assertEquals(0, first.version());
        String body = mapper.writeValueAsString(first);
        var saved = controller.save(body);
        assertEquals(1, saved.version());
        assertEquals(saved, controller.config());
        assertFalse(controller.status().ordersEnabled());
        assertEquals("UNVERIFIED", controller.status().exam());
        assertThrows(FundService.StaleRevision.class, () -> controller.save(body));
        AuthUserContext.runAs("fund-test-b", () -> {
            assertEquals(0, controller.config().version());
            controller.save(body);
        });
        controller.save(mapper.writeValueAsString(saved));
        assertEquals(1L, AuthUserContext.callAs("fund-test-b", () -> controller.config().version()).longValue());
        assertEquals(2L, jdbc.queryForObject("select count(*) from quant_fund_research_journal where user_name=?",
                Long.class, "fund-test-a").longValue());
        AuthUserContext.clear();
        assertThrows(SecurityException.class, controller::config);
    }

    @Test
    void invalidJsonCannotChangeLeverageOrAssertApproval() throws Exception {
        String body = mapper.writeValueAsString(controller.config());
        assertThrows(IllegalArgumentException.class, () -> controller.save(body.replace("\"maxLeverage\":20", "\"maxLeverage\":20.5")));
        assertThrows(IllegalArgumentException.class, () -> controller.save("{\"ordersEnabled\":true," + body.substring(1)));
        assertThrows(IllegalArgumentException.class, () -> controller.save("{\"version\":0," + body.substring(1)));
        assertThrows(IllegalArgumentException.class, () -> controller.save(body + "{}"));
        assertEquals(0, controller.config().version());
    }

    @Test
    void brakeSurvivesNewServiceAndEditingConfigNeverResetsRiskOrApprovesAnOrder() {
        Instant now = Instant.now();
        var snapshot = new FundRisk.Snapshot(now, now, LocalDate.ofInstant(now, FundRisk.ZONE),
                new BigDecimal("860"), new BigDecimal("1000"), new BigDecimal("850"), true,true,true);
        assertEquals("DRAWDOWN", service.assess(snapshot, null).reason());
        var reopened = new FundService(repository, mapper);
        var locked = reopened.status();
        assertEquals("DRAWDOWN", locked.brake());
        assertThrows(FundService.StaleRevision.class, () -> reopened.requestReview(locked.revision() - 1));
        assertTrue(reopened.requestReview(locked.revision()).reviewRequested());
        var old = reopened.config();
        reopened.save(new FundConfig(old.version(), new BigDecimal("2000"), 2, 10,
                old.trade(), old.daily(), old.drawdown()));
        assertEquals("DRAWDOWN", service.status().brake());
        assertFalse(service.status().reviewRequested());
        assertFalse(service.status().ordersEnabled());
        assertEquals(3L, service.status().revision());
    }
}

package com.example.quant.system;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest(properties = {"trading.mode=DEMO",
        "spring.datasource.url=jdbc:h2:mem:only_auto_permission;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AutoEntryPermissionTest {
    @Autowired SystemControlRepository repository;
    @Autowired PlatformTransactionManager transactions;

    @Test void permissionUsesFreshCommittedRevisionWhileOuterEvaluationStillSeesOldFlag() {
        var properties = new TradingProperties(TradingMode.DEMO,true,60,false);
        var first = new SystemControlService(properties, repository);
        AuthUserContext.runAs("alice", () -> {
            first.resume();
            first.enableAutoTrade(BigDecimal.TEN);
            var other = new SystemControlService(properties, repository);
            try (var guard = first.autoEntryPermit().activate()) {
                var evaluate = new TransactionTemplate(transactions);
                evaluate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
                evaluate.executeWithoutResult(tx -> {
                    var old = repository.findById("GLOBAL").orElseThrow();
                    assertThat(old.isAutoTradeEnabled()).isTrue();
                    SystemControlService.requireCurrentAutoEntry();
                    var operator = new TransactionTemplate(transactions);
                    operator.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    operator.executeWithoutResult(t -> other.disableAutoTrade());
                    assertThat(repository.findById("GLOBAL").orElseThrow().isAutoTradeEnabled()).isTrue();
                    assertThatThrownBy(SystemControlService::requireCurrentAutoEntry)
                            .hasMessage("AUTO_TRADE_AUTHORIZATION_CHANGED");
                    operator.executeWithoutResult(t -> other.enableAutoTrade(BigDecimal.TEN));
                    assertThatThrownBy(SystemControlService::requireCurrentAutoEntry)
                            .hasMessage("AUTO_TRADE_AUTHORIZATION_CHANGED");
                });
            }
            // Re-read as a new operator session. Only the new revision can continue.
            var restarted = new SystemControlService(properties, repository);
            try (var ignored = restarted.autoEntryPermit().activate()) {
                SystemControlService.requireCurrentAutoEntry();
                assertThatThrownBy(() -> AuthUserContext.runAs("bob", SystemControlService::requireCurrentAutoEntry))
                        .hasMessage("AUTO_TRADE_AUTHORIZATION_CHANGED");
            }
        });
        SystemControlService.requireCurrentAutoEntry();
    }
}

package com.example.quant.account;

import com.example.quant.account.dto.OkxAccountBindRequest;
import com.example.quant.agent.platform.SingleSymbolAccountLock;
import com.example.quant.auth.AuthUserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.*;

@DataJpaTest(showSql = false, properties = {
        "spring.datasource.url=jdbc:h2:mem:binding_exposure;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
        "spring.flyway.url=jdbc:h2:mem:binding_exposure;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.flyway.enabled=true","spring.flyway.user=sa","spring.flyway.password=",
        "spring.jpa.hibernate.ddl-auto=none","trading.mode=DEMO"
})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({OkxAccountBindingService.class, BindingExposureGuard.class, JpaOkxCredentialStore.class,
        SingleSymbolAccountLock.class, BindingExposureGuardJpaTest.Fixtures.class})
class BindingExposureGuardJpaTest {
    @TestConfiguration
    static class Fixtures {
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean OkxCredentialCodec codec() {
            return new AesGcmOkxCredentialCodec(Base64.getEncoder().encodeToString(new byte[32]));
        }
    }

    @Autowired OkxAccountBindingService bindings;
    @Autowired JpaOkxCredentialRepository credentials;
    @Autowired JdbcTemplate db;

    @Test void committedUnbindLeavesAnInactiveIdentityButNoActiveAuthority() {
        String owner = "fixture-"+UUID.randomUUID();
        AuthUserContext.runAs(owner, () -> {
            assertThat(credentials.existsByUserName(owner)).isFalse();
            bindings.bind(new OkxAccountBindRequest("first", "fixture", "fixture"));
            var original = credentials.activeBindingIds(owner);
            assertThat(original).hasSize(1);
            db.update("""
                    insert into exchange_position_state(user_name,exchange_mode,inst_id,pos_side,size_value,ownership,reason,updated_at)
                    values(?,'DEMO','BTC-USDT-SWAP','net',-1,'UNMANAGED','fixture',current_timestamp)
                    """,owner);
            bindings.unbind();
            assertThat(credentials.existsByUserName(owner)).isTrue();
            assertThat(credentials.activeBindingIds(owner)).isEmpty();
            assertThat(bindings.readOnlyCredentials()).isEmpty();
            assertThatThrownBy(() -> bindings.bind(new OkxAccountBindRequest("other","fixture","fixture")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("绑定未变更");
            assertThat(credentials.activeBindingIds(owner)).isEmpty();
            bindings.bind(new OkxAccountBindRequest("first", "updated", "fixture"));
            assertThat(credentials.activeBindingIds(owner)).hasSize(1).isNotEqualTo(original);
            assertThat(bindings.status().bound()).isTrue();
        });
    }
}

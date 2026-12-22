package com.example.quant.agent.platform;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.OkxCredentialCodec;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.account.dto.OkxAccountBindRequest;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountLockBindingTest {
    @Test void concurrentBindingChangesCannotEnterTheLockedOrderWindow() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:account_lock_" + UUID.randomUUID(), "sa", "");
        var lock = new SingleSymbolAccountLock(source);
        var store = mock(OkxCredentialStore.class);
        var bindings = new OkxAccountBindingService(new TradingProperties(TradingMode.DEMO,true,60,false),
                store, mock(OkxCredentialCodec.class));
        ReflectionTestUtils.setField(bindings, "accountLock", lock);
        var executor = Executors.newSingleThreadExecutor();
        var acquired = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var sending = executor.submit(() -> lock.run("alice",() -> {
                acquired.countDown();
                try { return release.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return false; }
            }));
            assertThat(acquired.await(5,TimeUnit.SECONDS)).isTrue();
            AuthUserContext.runAs("alice", () -> {
                assertThatThrownBy(bindings::unbind).hasMessageContaining("绑定未变更");
                assertThatThrownBy(() -> bindings.bind(new OkxAccountBindRequest("fixture","s","p")))
                        .hasMessageContaining("绑定未变更");
                verifyNoInteractions(store);
            });
            release.countDown();
            assertThat(sending.get(5,TimeUnit.SECONDS)).isTrue();
            AuthUserContext.runAs("alice",bindings::unbind);
            verify(store).deleteActive("alice");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }
}

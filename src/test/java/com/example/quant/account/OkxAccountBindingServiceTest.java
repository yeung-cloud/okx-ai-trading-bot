package com.example.quant.account;

import com.example.quant.account.dto.OkxAccountBindRequest;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.config.TradingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class OkxAccountBindingServiceTest {
    @Test void accountBusyRejectsBothBindingChangesWithoutTouchingExistingCredentials() {
        var store = new InMemoryOkxCredentialStore();
        var service = newService(store);
        var lock = mock(com.example.quant.agent.platform.SingleSymbolAccountLock.class);
        AuthUserContext.runAs("alice", () -> {
            service.bind(new OkxAccountBindRequest("existing-fixture","s","p"));
            var current = store.findActive("alice");
            org.springframework.test.util.ReflectionTestUtils.setField(service,"accountLock",lock);
            assertThrows(IllegalStateException.class, service::unbind);
            assertThrows(IllegalStateException.class,
                    () -> service.bind(new OkxAccountBindRequest("replacement","s","p")));
            assertEquals(current, store.findActive("alice"));
            verify(lock,org.mockito.Mockito.times(2)).run(org.mockito.ArgumentMatchers.eq("alice"),
                    org.mockito.ArgumentMatchers.any());
        });
    }

    @Test
    void legacyReadCannotReactivateARevokedBindingDuringReconnect() {
        var store = mock(OkxCredentialStore.class);
        var service = newService(store);
        var legacy = java.util.Base64.getEncoder().encodeToString("fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var revoked = new StoredOkxCredential(legacy, legacy, legacy, "****");
        org.mockito.Mockito.when(store.findActive("alice"))
                .thenReturn(Optional.of(revoked)).thenReturn(Optional.empty());
        AuthUserContext.runAs("alice", () -> {
            assertTrue(service.credentials().isPresent());
            assertTrue(service.readOnlyCredentials().isEmpty());
            verify(store,org.mockito.Mockito.never()).saveActive(
                    org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        });
    }

    @Test
    void bindsCredentialsIntoStoreAndReturnsMaskedStatus() {
        InMemoryOkxCredentialStore store = new InMemoryOkxCredentialStore();
        OkxAccountBindingService service = newService(store);

        var status = service.bind(new OkxAccountBindRequest(
                "abc123456789",
                "secret-value",
                "passphrase-value"
        ));

        assertTrue(status.bound());
        assertEquals("abc1****6789", status.maskedApiKey());
        assertEquals(TradingMode.DISABLED, status.tradingMode());
        assertTrue(store.findActive().isPresent());
        StoredOkxCredential stored = store.findActive().orElseThrow();
        assertTrue(stored.encodedSecret().startsWith("v1:"));
        assertFalse(stored.encodedSecret().contains("secret-value"));
    }

    @Test
    void rejectsBlankCredentialFields() {
        OkxAccountBindingService service = newService(new InMemoryOkxCredentialStore());

        assertThrows(IllegalArgumentException.class, () -> service.bind(new OkxAccountBindRequest(
                "abc123456789",
                " ",
                "passphrase-value"
        )));
    }

    @Test
    void credentialsSurviveNewServiceInstanceReadingSameStore() {
        InMemoryOkxCredentialStore store = new InMemoryOkxCredentialStore();
        newService(store).bind(new OkxAccountBindRequest("abc123456789", "secret-value", "passphrase-value"));

        OkxAccountBindingService restartedService = newService(store);

        assertTrue(restartedService.status().bound());
        assertEquals("abc1****6789", restartedService.status().maskedApiKey());
        assertEquals(new OkxAccountBindingService.OkxCredentials(
                "abc123456789",
                "secret-value",
                "passphrase-value"
        ), restartedService.credentials().orElseThrow());
    }

    @Test
    void bindsCredentialsOnlyForCurrentUser() {
        InMemoryOkxCredentialStore store = new InMemoryOkxCredentialStore();
        OkxAccountBindingService service = newService(store);

        AuthUserContext.runAs("alice", () -> service.bind(new OkxAccountBindRequest(
                "alice123456789",
                "alice-secret",
                "alice-passphrase"
        )));

        AuthUserContext.runAs("bob", () -> {
            assertFalse(service.status().bound());
            assertFalse(service.credentials().isPresent());
        });
        AuthUserContext.runAs("alice", () -> {
            assertTrue(service.status().bound());
            assertEquals("alic****6789", service.status().maskedApiKey());
            assertEquals("alice123456789", service.credentials().orElseThrow().apiKey());
        });
    }

    @Test
    void unbindClearsStoredCredentials() {
        InMemoryOkxCredentialStore store = new InMemoryOkxCredentialStore();
        OkxAccountBindingService service = newService(store);
        service.bind(new OkxAccountBindRequest("abc123456789", "secret-value", "passphrase-value"));

        var status = service.unbind();

        assertFalse(status.bound());
        assertEquals("", status.maskedApiKey());
        assertFalse(service.credentials().isPresent());
        assertFalse(store.findActive().isPresent());
    }

    @Test
    void successfulBindingPublishesRecoveryEventWithoutCredentials() {
        InMemoryOkxCredentialStore store = new InMemoryOkxCredentialStore();
        OkxAccountBindingService service = newService(store);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        service.configureEventPublisher(publisher);

        AuthUserContext.runAs("alice", () -> service.bind(new OkxAccountBindRequest(
                "abc123456789", "secret-value", "passphrase-value")));

        verify(publisher).publishEvent(new OkxAccountBoundEvent("alice"));
    }

    private static OkxAccountBindingService newService(OkxCredentialStore store) {
        return new OkxAccountBindingService(
                new TradingProperties("SEMI_AUTO", true, false, 120, false),
                store,
                new AesGcmOkxCredentialCodec("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        );
    }

    private static final class InMemoryOkxCredentialStore implements OkxCredentialStore {
        private final Map<String, StoredOkxCredential> rows = new HashMap<>();

        @Override
        public Optional<StoredOkxCredential> findActive(String username) {
            return Optional.ofNullable(rows.get(username));
        }

        @Override
        public void saveActive(String username, StoredOkxCredential credential) {
            rows.put(username, credential);
        }

        @Override
        public void deleteActive(String username) {
            rows.remove(username);
        }
    }
}

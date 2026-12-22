package com.example.quant.account;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BoundAccountIsolationTest {
    @Test void aCaseInsensitiveLookupCannotExposeOrDeactivateADifferentOwnersBinding() {
        var repo = mock(JpaOkxCredentialRepository.class);
        var row = new JpaOkxCredentialEntity();
        row.setUserName("Alice");
        row.setActive(true);
        when(repo.findFirstByUserNameAndActiveTrueOrderByUpdatedAtDesc("alice")).thenReturn(Optional.of(row));
        when(repo.findAllByUserNameAndActiveTrue("alice")).thenReturn(List.of(row));
        var store = new JpaOkxCredentialStore(repo);
        assertThat(store.findActive("alice")).isEmpty();
        store.deleteActive("alice");
        verify(repo,never()).save(any());
    }
}

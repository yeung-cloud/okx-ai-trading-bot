package com.example.quant.account;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaOkxCredentialRepository extends JpaRepository<JpaOkxCredentialEntity, Long> {
    /** Includes revoked bindings so an explicit unbind cannot fall back to system credentials. */
    boolean existsByUserName(String userName);

    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @org.springframework.data.jpa.repository.Query("""
            select c.id from JpaOkxCredentialEntity c where c.userName=:owner and c.active=true order by c.id
            """)
    List<Long> activeBindingIds(String owner);

    /** One projection before a scan is enqueued. The credential material never enters a worker queue. */
    @org.springframework.data.jpa.repository.Query("""
            select c.userName,c.id from JpaOkxCredentialEntity c
            where c.userName in :owners and c.active=true order by c.id
            """)
    List<Object[]> activeBindingsFor(java.util.Collection<String> owners);

    Optional<JpaOkxCredentialEntity> findFirstByActiveTrueOrderByUpdatedAtDesc();

    Optional<JpaOkxCredentialEntity> findFirstByUserNameAndActiveTrueOrderByUpdatedAtDesc(String userName);

    List<JpaOkxCredentialEntity> findAllByUserNameAndActiveTrue(String userName);
}

package com.tirestore.identityaccess.bootstrap;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Repository
public class SystemBootstrapStateRepository {

    @PersistenceContext
    private EntityManager entityManager;

    public Optional<SystemBootstrapState> findInitialSuperAdmin() {
        return Optional.ofNullable(entityManager.find(
                SystemBootstrapState.class, SystemBootstrapState.INITIAL_SUPER_ADMIN));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public SystemBootstrapState insertInitialSuperAdmin(UUID employeeId, String issuer, String subject) {
        var state = new SystemBootstrapState(employeeId, issuer, subject);
        entityManager.persist(state);
        entityManager.flush();
        return state;
    }
}

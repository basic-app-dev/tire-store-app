package com.tirestore.identityaccess.lifecycle;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class EmployeeLifecycleAuditLogRepository {

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional
    public void append(EmployeeLifecycleAuditLog event) {
        entityManager.persist(event);
    }
}

package com.tirestore.identityaccess.provisioning;

import jakarta.persistence.EntityManager;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EmployeeProvisioningAttemptRepository
        extends Repository<EmployeeProvisioningAttempt, UUID>, EmployeeProvisioningAttemptOperations {

    /**
     * Makes a new attempt with no assigned ID persistent in the caller's write transaction.
     * PostgreSQL constraints are checked when that transaction flushes.
     *
     * @throws org.springframework.dao.InvalidDataAccessApiUsageException if the attempt already has an ID
     * @throws IllegalTransactionStateException if the caller has no write transaction
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    void insert(EmployeeProvisioningAttempt attempt);

    Optional<EmployeeProvisioningAttempt> findByRequestingEmployeeIdAndIdempotencyKey(
            UUID requestingEmployeeId, UUID idempotencyKey);

    @Query(value = """
            SELECT *
            FROM identity_access.employee_provisioning_attempts
            WHERE lower(target_email) = lower(:targetEmail)
            """ + EmployeeProvisioningAttemptOperationsImpl.ACTIVE_STATUS_FILTER, nativeQuery = true)
    Optional<EmployeeProvisioningAttempt> findActiveByTargetEmail(@Param("targetEmail") String targetEmail);

    /**
     * Locks at most {@code batchSize} eligible attempts in the caller's write transaction.
     * A retry or lease is due when its timestamp is at or before PostgreSQL's statement start.
     * The transaction retains the locks until commit or rollback.
     *
     * <p>TIRE-207 must durably schedule recovery or establish initial processing ownership
     * when creating an attempt. TIRE-210 must persist a claim with a 30-second lease,
     * worker_owner and attempt_version CAS fencing in this same transaction.
     * Polling alone establishes no durable ownership. PostgreSQL locks and leases
     * cannot fence external Keycloak REST calls.
     *
     * @throws org.springframework.dao.InvalidDataAccessApiUsageException if batchSize is less than one
     * @throws IllegalTransactionStateException if the caller has no write transaction
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    List<EmployeeProvisioningAttempt> lockRecoverableAttempts(int batchSize);
}

interface EmployeeProvisioningAttemptOperations {

    void insert(EmployeeProvisioningAttempt attempt);

    List<EmployeeProvisioningAttempt> lockRecoverableAttempts(int batchSize);
}

class EmployeeProvisioningAttemptOperationsImpl implements EmployeeProvisioningAttemptOperations {

    static final String ACTIVE_STATUS_FILTER = """
            AND status IN ('PENDING', 'KEYCLOAK_CREATED', 'EMPLOYEE_PERSISTED', 'COMPENSATING')
            """;

    private static final String RECOVERY_QUERY = """
            SELECT *
            FROM identity_access.employee_provisioning_attempts
            WHERE (
                (worker_owner IS NULL AND lease_expires_at IS NULL
                    AND next_retry_at <= statement_timestamp())
                OR
                (worker_owner IS NOT NULL AND lease_expires_at <= statement_timestamp()
                    AND (next_retry_at IS NULL OR next_retry_at <= statement_timestamp()))
            )
            """ + ACTIVE_STATUS_FILTER + """
            ORDER BY greatest(next_retry_at, lease_expires_at), created_at, id
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """;

    private final EntityManager entityManager;

    EmployeeProvisioningAttemptOperationsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void insert(EmployeeProvisioningAttempt attempt) {
        requireWriteTransaction("Attempt insertion");
        if (attempt.getId() != null) {
            throw new IllegalArgumentException("Attempt already has an ID");
        }
        entityManager.persist(attempt);
    }

    @Override
    public List<EmployeeProvisioningAttempt> lockRecoverableAttempts(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        requireWriteTransaction("Recovery polling");

        List<?> attempts = entityManager.createNativeQuery(RECOVERY_QUERY, EmployeeProvisioningAttempt.class)
                .setParameter("batchSize", batchSize)
                .getResultList();
        return attempts.stream().map(EmployeeProvisioningAttempt.class::cast).toList();
    }

    private void requireWriteTransaction(String operation) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !entityManager.isJoinedToTransaction()) {
            throw new IllegalTransactionStateException(operation + " requires a caller-owned JPA write transaction");
        }
    }
}

package com.tirestore.identityaccess.lifecycle;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SourceType;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "employee_lifecycle_sync_tasks", schema = "identity_access",
        uniqueConstraints = @UniqueConstraint(name = "uq_lifecycle_sync_employee_op",
                columnNames = {"employee_id", "operation_id"}))
public class EmployeeLifecycleSyncTask {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "employee_id", nullable = false, updatable = false)
    private UUID employeeId;

    @Column(name = "operation_id", nullable = false, updatable = false)
    private UUID operationId;

    @Column(name = "expected_lifecycle_version", nullable = false, updatable = false)
    private long expectedLifecycleVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "operation_type", nullable = false, updatable = false, length = 32)
    private OperationType operationType;

    @Column(name = "intended_keycloak_enabled", updatable = false)
    private Boolean intendedKeycloakEnabled;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private Status status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_retry_at", nullable = false)
    private Instant nextRetryAt;

    @Column(name = "failure_reason", length = 256)
    private String failureReason;

    @Column(name = "worker_owner", length = 128)
    private String workerOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Version
    @Column(name = "task_version", nullable = false)
    private int taskVersion;

    @CreationTimestamp(source = SourceType.DB)
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp(source = SourceType.DB)
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected EmployeeLifecycleSyncTask() {
    }

    public EmployeeLifecycleSyncTask(UUID employeeId, UUID operationId, long expectedLifecycleVersion,
                                     OperationType operationType, Instant nextRetryAt) {
        this.employeeId = employeeId;
        this.operationId = operationId;
        this.expectedLifecycleVersion = expectedLifecycleVersion;
        this.operationType = operationType;
        this.intendedKeycloakEnabled = switch (operationType) {
            case DEACTIVATE_KEYCLOAK -> false;
            case REACTIVATE_KEYCLOAK -> true;
            case RESEND_INVITATION -> null;
        };
        this.status = Status.PENDING;
        this.nextRetryAt = nextRetryAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getEmployeeId() {
        return employeeId;
    }

    public UUID getOperationId() {
        return operationId;
    }

    public long getExpectedLifecycleVersion() {
        return expectedLifecycleVersion;
    }

    public OperationType getOperationType() {
        return operationType;
    }

    public Boolean getIntendedKeycloakEnabled() {
        return intendedKeycloakEnabled;
    }

    public Status getStatus() {
        return status;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public Instant getNextRetryAt() {
        return nextRetryAt;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public String getWorkerOwner() {
        return workerOwner;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public int getTaskVersion() {
        return taskVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public enum OperationType {
        DEACTIVATE_KEYCLOAK,
        REACTIVATE_KEYCLOAK,
        RESEND_INVITATION
    }

    public enum Status {
        PENDING,
        COMPLETED,
        SUPERSEDED,
        FAILED
    }
}

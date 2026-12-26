package com.tirestore.identityaccess.provisioning;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(schema = "identity_access", name = "employee_provisioning_attempts")
public class EmployeeProvisioningAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "requesting_employee_id", nullable = false, updatable = false)
    private UUID requestingEmployeeId;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private UUID idempotencyKey;

    @Column(name = "request_hash", nullable = false, updatable = false, length = 64)
    private String requestHash;

    @Column(name = "target_email", nullable = false, length = 255)
    private String targetEmail;

    @Column(name = "target_first_name", nullable = false, length = 100)
    private String targetFirstName;

    @Column(name = "target_last_name", nullable = false, length = 100)
    private String targetLastName;

    @Column(name = "target_phone_number", length = 32)
    private String targetPhoneNumber;

    @Column(name = "target_employee_code", length = 64)
    private String targetEmployeeCode;

    @Column(name = "requested_role_name", nullable = false, length = 32)
    private String requestedRoleName;

    @Column(name = "requested_store_id")
    private UUID requestedStoreId;

    // Workflow changes use conditional SQL. Ordinary ORM updates must preserve the stored claim and state.
    @Column(name = "keycloak_issuer", columnDefinition = "text", updatable = false)
    private String keycloakIssuer;

    @Column(name = "keycloak_subject", columnDefinition = "text", updatable = false)
    private String keycloakSubject;

    @Column(name = "keycloak_provisioning_correlation_id", nullable = false, updatable = false)
    private UUID keycloakProvisioningCorrelationId;

    @Column(name = "employee_id", updatable = false)
    private UUID employeeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32, updatable = false)
    private EmployeeProvisioningAttemptStatus status;

    @Column(name = "attempt_count", nullable = false, updatable = false)
    private int attemptCount;

    @Column(name = "next_retry_at", updatable = false)
    private Instant nextRetryAt;

    @Column(name = "failure_reason", length = 256, updatable = false)
    private String failureReason;

    @Column(name = "worker_owner", length = 128, updatable = false)
    private String workerOwner;

    @Column(name = "lease_expires_at", updatable = false)
    private Instant leaseExpiresAt;

    // The database claim contract owns this value through explicit compare-and-set updates.
    @Column(name = "attempt_version", nullable = false, updatable = false)
    private int attemptVersion;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false, updatable = false)
    private Instant updatedAt;

    protected EmployeeProvisioningAttempt() {
    }

    public EmployeeProvisioningAttempt(UUID requestingEmployeeId, UUID idempotencyKey, String requestHash,
            String targetEmail, String targetFirstName, String targetLastName, String targetPhoneNumber,
            String targetEmployeeCode, String requestedRoleName, UUID requestedStoreId, Instant expiresAt,
            Instant createdAt) {
        this(requestingEmployeeId, idempotencyKey, requestHash, targetEmail, targetFirstName, targetLastName,
                targetPhoneNumber, targetEmployeeCode, requestedRoleName, requestedStoreId, expiresAt, createdAt, null);
    }

    EmployeeProvisioningAttempt(UUID requestingEmployeeId, UUID idempotencyKey, String requestHash,
            String targetEmail, String targetFirstName, String targetLastName, String targetPhoneNumber,
            String targetEmployeeCode, String requestedRoleName, UUID requestedStoreId, Instant expiresAt,
            Instant createdAt, Instant nextRetryAt) {
        this.requestingEmployeeId = Objects.requireNonNull(requestingEmployeeId);
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey);
        this.requestHash = Objects.requireNonNull(requestHash);
        this.targetEmail = Objects.requireNonNull(targetEmail);
        this.targetFirstName = Objects.requireNonNull(targetFirstName);
        this.targetLastName = Objects.requireNonNull(targetLastName);
        this.targetPhoneNumber = targetPhoneNumber;
        this.targetEmployeeCode = targetEmployeeCode;
        this.requestedRoleName = Objects.requireNonNull(requestedRoleName);
        this.requestedStoreId = requestedStoreId;
        this.keycloakProvisioningCorrelationId = UUID.randomUUID();
        this.status = EmployeeProvisioningAttemptStatus.PENDING;
        this.nextRetryAt = nextRetryAt;
        this.expiresAt = Objects.requireNonNull(expiresAt);
        this.createdAt = Objects.requireNonNull(createdAt);
        this.updatedAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getRequestingEmployeeId() {
        return requestingEmployeeId;
    }

    public UUID getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public String getTargetEmail() {
        return targetEmail;
    }

    public String getTargetFirstName() {
        return targetFirstName;
    }

    public String getTargetLastName() {
        return targetLastName;
    }

    public String getTargetPhoneNumber() {
        return targetPhoneNumber;
    }

    public String getTargetEmployeeCode() {
        return targetEmployeeCode;
    }

    public String getRequestedRoleName() {
        return requestedRoleName;
    }

    public UUID getRequestedStoreId() {
        return requestedStoreId;
    }

    public String getKeycloakIssuer() {
        return keycloakIssuer;
    }

    public String getKeycloakSubject() {
        return keycloakSubject;
    }

    public UUID getKeycloakProvisioningCorrelationId() {
        return keycloakProvisioningCorrelationId;
    }

    public UUID getEmployeeId() {
        return employeeId;
    }

    public EmployeeProvisioningAttemptStatus getStatus() {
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

    public int getAttemptVersion() {
        return attemptVersion;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}

package com.tirestore.identityaccess.bootstrap;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Generated;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "system_bootstrap_state", schema = "identity_access")
public class SystemBootstrapState {

    public static final String INITIAL_SUPER_ADMIN = "INITIAL_SUPER_ADMIN";

    @Id
    @Column(name = "bootstrap_key", nullable = false, updatable = false, length = 64)
    private String bootstrapKey;

    @Column(name = "bootstrapped_employee_id", nullable = false, updatable = false)
    private UUID bootstrappedEmployeeId;

    @Column(name = "identity_issuer", nullable = false, updatable = false, columnDefinition = "text")
    private String identityIssuer;

    @Column(name = "identity_subject", nullable = false, updatable = false, columnDefinition = "text")
    private String identitySubject;

    @Generated
    @Column(name = "completed_at", nullable = false, insertable = false, updatable = false)
    private Instant completedAt;

    protected SystemBootstrapState() {
    }

    SystemBootstrapState(UUID employeeId, String issuer, String subject) {
        this.bootstrapKey = INITIAL_SUPER_ADMIN;
        this.bootstrappedEmployeeId = employeeId;
        this.identityIssuer = issuer;
        this.identitySubject = subject;
    }

    public String getBootstrapKey() {
        return bootstrapKey;
    }

    public UUID getBootstrappedEmployeeId() {
        return bootstrappedEmployeeId;
    }

    public String getIdentityIssuer() {
        return identityIssuer;
    }

    public String getIdentitySubject() {
        return identitySubject;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}

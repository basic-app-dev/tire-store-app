package com.tirestore.identityaccess.employee;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SourceType;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(schema = "identity_access", name = "employees", uniqueConstraints =
        @UniqueConstraint(name = "uq_employees_oidc_identity", columnNames = {"identity_issuer", "identity_subject"}))
public class Employee {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "identity_issuer", nullable = false, columnDefinition = "text")
    private String identityIssuer;

    @Column(name = "identity_subject", nullable = false, columnDefinition = "text")
    private String identitySubject;

    @Column(nullable = false, length = 255, unique = true)
    private String email;

    @Column(name = "first_name", nullable = false, length = 100)
    private String firstName;

    @Column(name = "last_name", nullable = false, length = 100)
    private String lastName;

    @Column(name = "phone_number", length = 32)
    private String phoneNumber;

    @Column(name = "employee_code", length = 64, unique = true)
    private String employeeCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_status", nullable = false, length = 32)
    private EmployeeAccountStatus accountStatus = EmployeeAccountStatus.PENDING_INVITATION;

    // This business counter changes on lifecycle transitions, independently of Hibernate updates.
    @Column(name = "lifecycle_version", nullable = false)
    private long lifecycleVersion;

    @Column(name = "invitation_sent_at")
    private Instant invitationSentAt;

    @Column(name = "activated_at")
    private Instant activatedAt;

    @Column(name = "deactivated_at")
    private Instant deactivatedAt;

    @Column(name = "deactivated_by_employee_id")
    private UUID deactivatedByEmployeeId;

    @Column(name = "created_by_employee_id")
    private UUID createdByEmployeeId;

    @CreationTimestamp(source = SourceType.DB)
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp(source = SourceType.DB)
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Employee() {
    }

    public Employee(String identityIssuer, String identitySubject, String email, String firstName, String lastName,
                    String phoneNumber, String employeeCode, UUID createdByEmployeeId) {
        this.identityIssuer = identityIssuer;
        this.identitySubject = identitySubject;
        this.email = email;
        this.firstName = firstName;
        this.lastName = lastName;
        this.phoneNumber = phoneNumber;
        this.employeeCode = employeeCode;
        this.createdByEmployeeId = createdByEmployeeId;
    }

    public UUID getId() {
        return id;
    }

    public String getIdentityIssuer() {
        return identityIssuer;
    }

    public String getIdentitySubject() {
        return identitySubject;
    }

    public String getEmail() {
        return email;
    }

    public String getFirstName() {
        return firstName;
    }

    public String getLastName() {
        return lastName;
    }

    public String getPhoneNumber() {
        return phoneNumber;
    }

    public String getEmployeeCode() {
        return employeeCode;
    }

    public EmployeeAccountStatus getAccountStatus() {
        return accountStatus;
    }

    public long getLifecycleVersion() {
        return lifecycleVersion;
    }

    public Instant getInvitationSentAt() {
        return invitationSentAt;
    }

    public Instant getActivatedAt() {
        return activatedAt;
    }

    public Instant getDeactivatedAt() {
        return deactivatedAt;
    }

    public UUID getDeactivatedByEmployeeId() {
        return deactivatedByEmployeeId;
    }

    public UUID getCreatedByEmployeeId() {
        return createdByEmployeeId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}

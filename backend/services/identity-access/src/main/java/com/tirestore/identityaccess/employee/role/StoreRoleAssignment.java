package com.tirestore.identityaccess.employee.role;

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
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SourceType;

@Entity
@Table(schema = "identity_access", name = "store_role_assignments")
public class StoreRoleAssignment {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "employee_id", nullable = false)
    private UUID employeeId;

    @Column(name = "store_id", nullable = false)
    private UUID storeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "role_name", nullable = false, length = 32)
    private StoreRole role;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    @Column(name = "assigned_by_employee_id")
    private UUID assignedByEmployeeId;

    @CreationTimestamp(source = SourceType.DB)
    @Column(name = "assigned_at", nullable = false, updatable = false)
    private Instant assignedAt;

    @Column(name = "revoked_by_employee_id")
    private UUID revokedByEmployeeId;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected StoreRoleAssignment() {
    }

    public StoreRoleAssignment(UUID employeeId, UUID storeId, StoreRole role, UUID assignedByEmployeeId) {
        this.employeeId = employeeId;
        this.storeId = storeId;
        this.role = role;
        this.assignedByEmployeeId = assignedByEmployeeId;
    }

    public UUID getId() {
        return id;
    }

    public UUID getEmployeeId() {
        return employeeId;
    }

    public UUID getStoreId() {
        return storeId;
    }

    public StoreRole getRole() {
        return role;
    }

    public boolean isActive() {
        return active;
    }

    public UUID getAssignedByEmployeeId() {
        return assignedByEmployeeId;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public UUID getRevokedByEmployeeId() {
        return revokedByEmployeeId;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }
}

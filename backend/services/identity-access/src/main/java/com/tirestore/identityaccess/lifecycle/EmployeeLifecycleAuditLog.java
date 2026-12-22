package com.tirestore.identityaccess.lifecycle;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Immutable
@Table(name = "employee_lifecycle_audit_log", schema = "identity_access")
public class EmployeeLifecycleAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "employee_id", nullable = false)
    private UUID employeeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 32)
    private EventType eventType;

    @Column(name = "from_status", length = 32)
    private String fromStatus;

    @Column(name = "to_status", nullable = false, length = 32)
    private String toStatus;

    @Column(name = "actor_employee_id")
    private UUID actorEmployeeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "actor_type", nullable = false, length = 32)
    private ActorType actorType;

    @Column(length = 256)
    private String reason;

    @Column(name = "correlation_id")
    private UUID correlationId;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    protected EmployeeLifecycleAuditLog() {
    }

    public EmployeeLifecycleAuditLog(UUID employeeId, EventType eventType, String fromStatus, String toStatus,
                                     UUID actorEmployeeId, ActorType actorType, String reason, UUID correlationId) {
        this.employeeId = employeeId;
        this.eventType = eventType;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.actorEmployeeId = actorEmployeeId;
        this.actorType = actorType;
        this.reason = reason;
        this.correlationId = correlationId;
    }

    public UUID getId() {
        return id;
    }

    public enum EventType {
        BOOTSTRAP_CREATED,
        PROVISIONED,
        INVITATION_SENT,
        ACTIVATED,
        DEACTIVATED,
        REACTIVATED
    }

    public enum ActorType {
        EMPLOYEE,
        SYSTEM_BOOTSTRAP,
        RECOVERY_WORKER
    }
}

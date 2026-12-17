package com.tirestore.identityaccess.employee.authorization;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.EmployeeRepository;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository.LockedAssignment;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_INPUT;

@Component
class EmployeeAuthorizationLock {

    private final JdbcClient jdbc;
    private final EntityManager entityManager;
    private final EmployeeRepository employees;
    private final StoreRoleAssignmentRepository storeRoles;
    private final GlobalRoleAssignmentRepository globalRoles;

    EmployeeAuthorizationLock(JdbcClient jdbc, EntityManager entityManager, EmployeeRepository employees,
            StoreRoleAssignmentRepository storeRoles, GlobalRoleAssignmentRepository globalRoles) {
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.employees = employees;
        this.storeRoles = storeRoles;
        this.globalRoles = globalRoles;
    }

    LockedEmployees lock(UUID callerId, UUID targetId) {
        return lock(callerId, targetId, null);
    }

    LockedEmployees lock(UUID callerId, UUID targetId, String leadingLock) {
        if (callerId == null || targetId == null) {
            throw new EmployeeAuthorizationException(INVALID_INPUT);
        }
        requireWriteTransaction();
        if (leadingLock != null) {
            acquire(leadingLock);
        }
        List<UUID> ids = orderedEmployeeIds(callerId, targetId);
        ids.forEach(id -> acquire("emp-authz:" + id));

        List<Employee> rows = ids.stream()
                .flatMap(id -> employees.findByIdForUpdate(id).stream())
                .toList();
        var locked = new HashMap<UUID, LockedEmployee>();
        for (Employee row : rows) {
            UUID id = row.getId();
            List<LockedAssignment> storeAssignments = storeRoles.lockActiveByEmployeeId(id);
            List<UUID> adminAssignments = globalRoles.lockActiveSuperAdminIds(id);
            // The native lock query can return an Employee already present in the persistence context.
            entityManager.refresh(row);
            locked.put(id, new LockedEmployee(row.getAccountStatus(), storeAssignments, adminAssignments));
        }
        return new LockedEmployees(locked.get(callerId), locked.get(targetId));
    }

    static List<UUID> orderedEmployeeIds(UUID callerId, UUID targetId) {
        // Fixed-width UUID text sorts in PostgreSQL UUID order, including across the high-bit boundary.
        return Stream.of(callerId, targetId).distinct().sorted(Comparator.comparing(UUID::toString)).toList();
    }

    private void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !entityManager.isJoinedToTransaction()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Employee authorization requires the caller's JPA write transaction");
        }
        String isolation = jdbc.sql("SHOW transaction_isolation").query(String.class).single();
        if (!"read committed".equals(isolation)) {
            throw new IllegalTransactionStateException("Employee authorization requires READ COMMITTED");
        }
        // An automatic JPA flush before a native query could acquire row locks out of order.
        if (entityManager.unwrap(Session.class).isDirty()) {
            throw new IllegalTransactionStateException("Run employee authorization before changing managed entities");
        }
    }

    private void acquire(String namespace) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:namespace, 0))")
                .param("namespace", namespace)
                .query((result, rowNumber) -> Boolean.TRUE)
                .single();
    }

    record LockedEmployee(EmployeeAccountStatus status, List<LockedAssignment> storeRoles, List<UUID> superAdminIds) {
        boolean isSuperAdmin() {
            return !superAdminIds.isEmpty();
        }
    }

    record LockedEmployees(LockedEmployee caller, LockedEmployee target) {}
}

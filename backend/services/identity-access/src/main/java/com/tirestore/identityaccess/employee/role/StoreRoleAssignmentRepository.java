package com.tirestore.identityaccess.employee.role;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface StoreRoleAssignmentRepository extends JpaRepository<StoreRoleAssignment, UUID> {

    @Query("""
            select assignment from StoreRoleAssignment assignment
            where assignment.employeeId = :employeeId and assignment.active = true
            """)
    List<StoreRoleAssignment> findActiveByEmployeeId(@Param("employeeId") UUID employeeId);

    @Query("""
            select assignment from StoreRoleAssignment assignment
            where assignment.storeId = :storeId and assignment.active = true
            """)
    List<StoreRoleAssignment> findActiveByStoreId(@Param("storeId") UUID storeId);

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT id, store_id AS "storeId", role_name AS "roleName"
            FROM identity_access.store_role_assignments
            WHERE employee_id = :employeeId AND is_active
            ORDER BY id
            FOR UPDATE
            """, nativeQuery = true)
    List<LockedAssignment> lockActiveByEmployeeId(@Param("employeeId") UUID employeeId);

    interface LockedAssignment {
        UUID getId();
        UUID getStoreId();
        String getRoleName();
    }
}

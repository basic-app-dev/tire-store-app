package com.tirestore.identityaccess.employee.role;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface GlobalRoleAssignmentRepository extends JpaRepository<GlobalRoleAssignment, UUID> {

    @Query("""
            select assignment from GlobalRoleAssignment assignment
            where assignment.employeeId = :employeeId and assignment.active = true
            """)
    List<GlobalRoleAssignment> findActiveByEmployeeId(@Param("employeeId") UUID employeeId);

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT id
            FROM identity_access.global_role_assignments
            WHERE employee_id = :employeeId AND is_active AND role_name = 'super_admin'
            ORDER BY id
            FOR UPDATE
            """, nativeQuery = true)
    List<UUID> lockActiveSuperAdminIds(@Param("employeeId") UUID employeeId);
}

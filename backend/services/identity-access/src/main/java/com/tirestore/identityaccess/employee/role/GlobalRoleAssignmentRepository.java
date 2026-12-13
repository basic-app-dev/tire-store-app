package com.tirestore.identityaccess.employee.role;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface GlobalRoleAssignmentRepository extends JpaRepository<GlobalRoleAssignment, UUID> {

    @Query("""
            select assignment from GlobalRoleAssignment assignment
            where assignment.employeeId = :employeeId and assignment.active = true
            """)
    List<GlobalRoleAssignment> findActiveByEmployeeId(@Param("employeeId") UUID employeeId);
}

package com.tirestore.identityaccess.employee.role;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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
}

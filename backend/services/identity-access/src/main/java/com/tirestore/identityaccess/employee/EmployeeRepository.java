package com.tirestore.identityaccess.employee;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface EmployeeRepository extends JpaRepository<Employee, UUID> {

    Optional<Employee> findByIdentityIssuerAndIdentitySubject(String identityIssuer, String identitySubject);

    @Query("select employee from Employee employee where employee.employeeCode = :employeeCode")
    Optional<Employee> findByEmployeeCode(@Param("employeeCode") String employeeCode);

    /** Holds the employee row lock until the caller's write transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            SELECT employee.*
            FROM identity_access.employees employee
            WHERE employee.id = :id
            FOR UPDATE
            """, nativeQuery = true)
    Optional<Employee> findByIdForUpdate(@Param("id") UUID id);
}

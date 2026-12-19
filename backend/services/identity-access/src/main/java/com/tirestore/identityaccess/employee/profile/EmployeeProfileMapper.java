package com.tirestore.identityaccess.employee.profile;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.profile.EmployeeProfileResponse.StoreRoleResponse;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignment;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;

public final class EmployeeProfileMapper {

    private EmployeeProfileMapper() {
    }

    /** Maps the employee and their already resolved assignments. */
    public static EmployeeProfileResponse toResponse(Employee employee, Collection<StoreRoleAssignment> storeRoles,
                                                     Collection<GlobalRoleAssignment> globalRoles) {
        UUID employeeId = employee.getId();
        List<StoreRoleResponse> currentStoreRoles = storeRoles.stream()
                .filter(StoreRoleAssignment::isActive)
                .filter(assignment -> employeeId != null && employeeId.equals(assignment.getEmployeeId()))
                .map(assignment -> new StoreRoleResponse(assignment.getStoreId(), assignment.getRole().value()))
                .toList();
        List<String> currentGlobalRoles = globalRoles.stream()
                .filter(GlobalRoleAssignment::isActive)
                .filter(assignment -> employeeId != null && employeeId.equals(assignment.getEmployeeId()))
                .map(assignment -> assignment.getRole().value())
                .toList();

        return new EmployeeProfileResponse(employeeId, employee.getEmployeeCode(), employee.getAccountStatus(),
                employee.getEmail(), employee.getFirstName(), employee.getLastName(), employee.getPhoneNumber(),
                currentStoreRoles, currentGlobalRoles);
    }
}

package com.tirestore.identityaccess.employee.profile;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tirestore.identityaccess.employee.EmployeeAccountStatus;

public record EmployeeProfileResponse(
        @JsonProperty("employee_id") UUID employeeId,
        @JsonProperty("employee_code") String employeeCode,
        @JsonProperty("account_status") EmployeeAccountStatus accountStatus,
        String email,
        @JsonProperty("first_name") String firstName,
        @JsonProperty("last_name") String lastName,
        @JsonProperty("phone_number") String phoneNumber,
        @JsonProperty("store_roles") List<StoreRoleResponse> storeRoles,
        @JsonProperty("global_roles") List<String> globalRoles) {

    public EmployeeProfileResponse {
        storeRoles = List.copyOf(storeRoles);
        globalRoles = List.copyOf(globalRoles);
    }

    public record StoreRoleResponse(
            @JsonProperty("store_id") UUID storeId,
            @JsonProperty("role_name") String roleName) {
    }
}

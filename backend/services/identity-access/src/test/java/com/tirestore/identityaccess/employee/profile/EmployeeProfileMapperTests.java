package com.tirestore.identityaccess.employee.profile;

import java.util.List;
import java.util.UUID;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.role.GlobalRole;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignment;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmployeeProfileMapperTests {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void serializesOnlyProfileFieldsAndCurrentRoleScope() {
        UUID employeeId = UUID.randomUUID();
        UUID storeId = UUID.randomUUID();
        Employee employee = mock(Employee.class);
        when(employee.getId()).thenReturn(employeeId);
        when(employee.getAccountStatus()).thenReturn(EmployeeAccountStatus.ACTIVE);
        when(employee.getEmployeeCode()).thenReturn("EMP-001");
        when(employee.getEmail()).thenReturn("an@example.test");
        when(employee.getFirstName()).thenReturn("An");
        when(employee.getLastName()).thenReturn("Nguyen");
        when(employee.getPhoneNumber()).thenReturn("+84123456789");
        when(employee.getIdentityIssuer()).thenReturn("https://employee.example.test");
        when(employee.getIdentitySubject()).thenReturn("private:opaque-subject");
        when(employee.getLifecycleVersion()).thenReturn(9L);
        when(employee.getCreatedByEmployeeId()).thenReturn(UUID.randomUUID());

        StoreRoleAssignment revokedStoreRole = mock(StoreRoleAssignment.class);
        when(revokedStoreRole.isActive()).thenReturn(false);
        when(revokedStoreRole.getEmployeeId()).thenReturn(employeeId);
        when(revokedStoreRole.getStoreId()).thenReturn(UUID.randomUUID());
        when(revokedStoreRole.getRole()).thenReturn(StoreRole.STORE_MANAGER);
        GlobalRoleAssignment revokedGlobalRole = mock(GlobalRoleAssignment.class);
        when(revokedGlobalRole.isActive()).thenReturn(false);
        when(revokedGlobalRole.getEmployeeId()).thenReturn(employeeId);
        when(revokedGlobalRole.getRole()).thenReturn(GlobalRole.SUPER_ADMIN);

        var response = EmployeeProfileMapper.toResponse(employee,
                List.of(new StoreRoleAssignment(employeeId, storeId, StoreRole.SHOP_WORKER, UUID.randomUUID()),
                        revokedStoreRole),
                List.of(new GlobalRoleAssignment(employeeId, GlobalRole.SUPER_ADMIN, UUID.randomUUID()),
                        revokedGlobalRole));

        assertThat(json.readTree(json.writeValueAsString(response))).isEqualTo(json.readTree("""
                {
                  "employee_id": "%s",
                  "employee_code": "EMP-001",
                  "account_status": "ACTIVE",
                  "email": "an@example.test",
                  "first_name": "An",
                  "last_name": "Nguyen",
                  "phone_number": "+84123456789",
                  "store_roles": [{"store_id": "%s", "role_name": "shop_worker"}],
                  "global_roles": ["super_admin"]
                }
                """.formatted(employeeId, storeId)));
    }

    @Test
    void excludesActiveAssignmentsBelongingToAnotherEmployee() {
        Employee employee = mock(Employee.class);
        when(employee.getId()).thenReturn(UUID.randomUUID());
        UUID otherEmployeeId = UUID.randomUUID();

        var response = EmployeeProfileMapper.toResponse(employee,
                List.of(new StoreRoleAssignment(otherEmployeeId, UUID.randomUUID(), StoreRole.STORE_MANAGER, null)),
                List.of(new GlobalRoleAssignment(otherEmployeeId, GlobalRole.SUPER_ADMIN, null)));

        assertThat(response.storeRoles()).isEmpty();
        assertThat(response.globalRoles()).isEmpty();
    }

    @Test
    void excludesAllAssignmentsWhenEmployeeIdIsNull() {
        Employee employee = new Employee("https://employee.example.test", "opaque-subject",
                "an@example.test", "An", "Nguyen", null, null, null);

        var response = EmployeeProfileMapper.toResponse(employee,
                List.of(new StoreRoleAssignment(null, UUID.randomUUID(), StoreRole.SHOP_WORKER, null)),
                List.of(new GlobalRoleAssignment(null, GlobalRole.SUPER_ADMIN, null)));

        assertThat(response.employeeId()).isNull();
        assertThat(response.storeRoles()).isEmpty();
        assertThat(response.globalRoles()).isEmpty();
    }

    @Test
    void keepsOptionalProfileFieldsNullableAndSerializesEmptyRoleArrays() {
        Employee employee = new Employee("https://employee.example.test", "opaque-subject",
                "an@example.test", "An", "Nguyen", null, null, null);
        var response = EmployeeProfileMapper.toResponse(employee, List.of(), List.of());
        var output = json.readTree(json.writeValueAsString(response));

        assertThat(response.employeeCode()).isNull();
        assertThat(response.phoneNumber()).isNull();
        assertThat(output.required("employee_code").isNull()).isTrue();
        assertThat(output.required("phone_number").isNull()).isTrue();
        assertThat(output.required("store_roles")).isEqualTo(json.readTree("[]"));
        assertThat(output.required("global_roles")).isEqualTo(json.readTree("[]"));
    }

    @ParameterizedTest
    @EnumSource(EmployeeAccountStatus.class)
    void serializesAccountStatusUsingApprovedValues(EmployeeAccountStatus accountStatus) {
        Employee employee = mock(Employee.class);
        when(employee.getAccountStatus()).thenReturn(accountStatus);

        var response = EmployeeProfileMapper.toResponse(employee, List.of(), List.of());
        var output = json.readTree(json.writeValueAsString(response));

        assertThat(output.required("account_status").asString()).isEqualTo(accountStatus.name());
    }
}

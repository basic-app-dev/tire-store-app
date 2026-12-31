package com.tirestore.identityaccess.employee.profile;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.EmployeeRepository;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException;
import com.tirestore.identityaccess.employee.role.GlobalRole;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignment;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.profile.AuthenticatedProfileIdentity.AccountClass.CUSTOMER;
import static com.tirestore.identityaccess.employee.profile.AuthenticatedProfileIdentity.AccountClass.EMPLOYEE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class EmployeeProfileServiceTests {

    private static final String ISSUER = "https://login.example.test/realms/CarZoneAuto/";
    private static final String SUBJECT = "Opaque:Subject/42 ";
    private static final AuthenticatedProfileIdentity EMPLOYEE_IDENTITY =
            new AuthenticatedProfileIdentity(ISSUER, SUBJECT, EMPLOYEE);

    private final EmployeeRepository employees = mock(EmployeeRepository.class);
    private final StoreRoleAssignmentRepository storeRoles = mock(StoreRoleAssignmentRepository.class);
    private final GlobalRoleAssignmentRepository globalRoles = mock(GlobalRoleAssignmentRepository.class);
    private final EmployeeProfileService service = new EmployeeProfileService(employees, storeRoles, globalRoles);

    @Test
    void resolvesExactIdentityAndHydratesActiveStoreAndGlobalRoles() {
        UUID employeeId = UUID.randomUUID();
        UUID storeId = UUID.randomUUID();
        Employee employee = mock(Employee.class);
        when(employee.getId()).thenReturn(employeeId);
        when(employee.getAccountStatus()).thenReturn(ACTIVE);
        when(employee.getEmployeeCode()).thenReturn("EMP-001");
        when(employees.findByIdentityIssuerAndIdentitySubject(ISSUER, SUBJECT)).thenReturn(Optional.of(employee));
        when(storeRoles.findActiveByEmployeeId(employeeId)).thenReturn(
                List.of(new StoreRoleAssignment(employeeId, storeId, StoreRole.SHOP_WORKER, null)));
        when(globalRoles.findActiveByEmployeeId(employeeId)).thenReturn(
                List.of(new GlobalRoleAssignment(employeeId, GlobalRole.SUPER_ADMIN, null)));

        var profile = service.getProfile(EMPLOYEE_IDENTITY);

        assertThat(profile.employeeId()).isEqualTo(employeeId);
        assertThat(profile.employeeCode()).isEqualTo("EMP-001");
        assertThat(profile.accountStatus()).isEqualTo(ACTIVE);
        assertThat(profile.storeRoles()).containsExactly(
                new EmployeeProfileResponse.StoreRoleResponse(storeId, "shop_worker"));
        assertThat(profile.globalRoles()).containsExactly("super_admin");
        verify(employees).findByIdentityIssuerAndIdentitySubject(ISSUER, SUBJECT);
        verify(storeRoles).findActiveByEmployeeId(employeeId);
        verify(globalRoles).findActiveByEmployeeId(employeeId);
        verifyNoMoreInteractions(employees, storeRoles, globalRoles);
    }

    @ParameterizedTest
    @EnumSource(value = EmployeeAccountStatus.class, names = {"PENDING_INVITATION", "INACTIVE"})
    void rejectsNonActiveEmployeesBeforeQueryingRoles(EmployeeAccountStatus status) {
        Employee employee = mock(Employee.class);
        when(employee.getAccountStatus()).thenReturn(status);
        when(employees.findByIdentityIssuerAndIdentitySubject(ISSUER, SUBJECT)).thenReturn(Optional.of(employee));

        assertForbidden(EMPLOYEE_IDENTITY);

        verifyNoInteractions(storeRoles, globalRoles);
    }

    @Test
    void rejectsUnknownEmployeeBeforeQueryingRoles() {
        assertForbidden(EMPLOYEE_IDENTITY);

        verify(employees).findByIdentityIssuerAndIdentitySubject(ISSUER, SUBJECT);
        verifyNoMoreInteractions(employees);
        verifyNoInteractions(storeRoles, globalRoles);
    }

    @ParameterizedTest
    @MethodSource("rejectedIdentities")
    void rejectsCustomerAndIncompleteIdentitiesBeforeAnyLookup(AuthenticatedProfileIdentity identity) {
        assertForbidden(identity);

        verifyNoInteractions(employees, storeRoles, globalRoles);
    }

    private static Stream<AuthenticatedProfileIdentity> rejectedIdentities() {
        return Stream.of(null, new AuthenticatedProfileIdentity(ISSUER, SUBJECT, CUSTOMER),
                new AuthenticatedProfileIdentity(ISSUER, SUBJECT, null),
                new AuthenticatedProfileIdentity(null, SUBJECT, EMPLOYEE),
                new AuthenticatedProfileIdentity(" ", SUBJECT, EMPLOYEE),
                new AuthenticatedProfileIdentity(ISSUER, null, EMPLOYEE),
                new AuthenticatedProfileIdentity(ISSUER, " ", EMPLOYEE));
    }

    private void assertForbidden(AuthenticatedProfileIdentity identity) {
        assertThatExceptionOfType(EmployeeAuthorizationException.class)
                .isThrownBy(() -> service.getProfile(identity))
                .satisfies(exception -> assertThat(exception.getCode()).isEqualTo(FORBIDDEN));
    }
}

package com.tirestore.identityaccess.employee.profile;

import java.util.UUID;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.EmployeeRepository;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.profile.AuthenticatedProfileIdentity.AccountClass.EMPLOYEE;

@Service
public class EmployeeProfileService {

    private final EmployeeRepository employees;
    private final StoreRoleAssignmentRepository storeRoles;
    private final GlobalRoleAssignmentRepository globalRoles;

    public EmployeeProfileService(EmployeeRepository employees, StoreRoleAssignmentRepository storeRoles,
                                  GlobalRoleAssignmentRepository globalRoles) {
        this.employees = employees;
        this.storeRoles = storeRoles;
        this.globalRoles = globalRoles;
    }

    /** Reads the employee and both role lists from one database snapshot. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EmployeeProfileResponse getProfile(AuthenticatedProfileIdentity identity) {
        if (identity == null || identity.accountClass() != EMPLOYEE
                || isMissing(identity.issuer()) || isMissing(identity.subject())) {
            throw EmployeeAuthorizationException.forbidden();
        }

        Employee employee = employees.findByIdentityIssuerAndIdentitySubject(identity.issuer(), identity.subject())
                .filter(candidate -> candidate.getAccountStatus() == ACTIVE)
                .orElseThrow(EmployeeAuthorizationException::forbidden);

        UUID employeeId = employee.getId();
        return EmployeeProfileMapper.toResponse(employee, storeRoles.findActiveByEmployeeId(employeeId),
                globalRoles.findActiveByEmployeeId(employeeId));
    }

    private static boolean isMissing(String value) {
        return value == null || value.isBlank();
    }
}

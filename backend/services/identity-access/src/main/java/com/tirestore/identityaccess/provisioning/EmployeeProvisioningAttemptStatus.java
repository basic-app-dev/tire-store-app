package com.tirestore.identityaccess.provisioning;

public enum EmployeeProvisioningAttemptStatus {
    PENDING,
    KEYCLOAK_CREATED,
    EMPLOYEE_PERSISTED,
    COMPLETED,
    COMPENSATING,
    REJECTED,
    FAILED
}

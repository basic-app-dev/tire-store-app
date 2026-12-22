package com.tirestore.identityaccess.provisioning;

import java.util.UUID;

/**
 * ACT-IDN-008 result data. The attempt ID identifies the pollable resource. The status is the
 * persisted attempt state and the application-owned employee ID is available after persistence.
 */
public record EmployeeProvisioningResponse(UUID attemptId, String status, UUID employeeId) {
}

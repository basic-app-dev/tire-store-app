package com.tirestore.identityaccess.provisioning;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.UUID;

/** ACT-IDN-016 status data. Employee ID and failure reason are present when applicable. */
public record EmployeeProvisioningStatusResponse(
        String status,
        @JsonProperty("employee_id") UUID employeeId,
        @JsonProperty("failure_reason") String failureReason,
        Instant createdAt,
        Instant updatedAt) {
}

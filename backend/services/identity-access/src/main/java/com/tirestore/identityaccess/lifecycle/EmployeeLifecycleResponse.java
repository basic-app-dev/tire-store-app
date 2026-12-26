package com.tirestore.identityaccess.lifecycle;

import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Result of a committed employee lifecycle transition. */
public record EmployeeLifecycleResponse(
        @JsonProperty("employee_id") UUID employeeId,
        @JsonProperty("account_status") String accountStatus,
        @JsonProperty("lifecycle_version") long lifecycleVersion,
        @JsonProperty("sync_status") String syncStatus) {

    private static final String INACTIVE = "INACTIVE";
    private static final String ACTIVE = "ACTIVE";
    private static final String PENDING_INVITATION = "PENDING_INVITATION";
    private static final String PENDING = "PENDING";
    private static final String COMPLETED = "COMPLETED";

    public EmployeeLifecycleResponse {
        Objects.requireNonNull(employeeId, "employeeId is required");
        switch (accountStatus) {
            case INACTIVE, ACTIVE, PENDING_INVITATION -> { }
            case null, default -> throw new IllegalArgumentException("unsupported account status");
        }
        if (lifecycleVersion < 0) {
            throw new IllegalArgumentException("lifecycleVersion must be non-negative");
        }
        if (!PENDING.equals(syncStatus) && !COMPLETED.equals(syncStatus)) {
            throw new IllegalArgumentException("unsupported synchronization status");
        }
    }

    /** Local deactivation committed and the Keycloak synchronization task was queued. */
    public static EmployeeLifecycleResponse deactivated(UUID employeeId, long lifecycleVersion) {
        return new EmployeeLifecycleResponse(employeeId, INACTIVE, lifecycleVersion, PENDING);
    }

    /** Keycloak re-enablement was confirmed and the resulting account status was committed. */
    public static EmployeeLifecycleResponse reactivated(UUID employeeId, long lifecycleVersion, String accountStatus) {
        if (!ACTIVE.equals(accountStatus) && !PENDING_INVITATION.equals(accountStatus)) {
            throw new IllegalArgumentException("reactivated account must be ACTIVE or PENDING_INVITATION");
        }
        return new EmployeeLifecycleResponse(employeeId, accountStatus, lifecycleVersion, COMPLETED);
    }
}

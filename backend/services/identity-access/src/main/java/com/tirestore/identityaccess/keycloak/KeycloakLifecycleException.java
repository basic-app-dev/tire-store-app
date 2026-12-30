package com.tirestore.identityaccess.keycloak;

public final class KeycloakLifecycleException extends RuntimeException {

    public enum Reason {
        REJECTED,
        AUTHENTICATION,
        PERMISSION,
        NOT_FOUND,
        CONFLICT,
        SERVER_ERROR,
        TIMEOUT,
        TRANSPORT,
        INVALID_RESPONSE
    }

    private final Reason reason;
    private final Integer httpStatus;
    private final boolean mutationMayHaveSucceeded;

    KeycloakLifecycleException(Reason reason, Integer httpStatus, boolean mutationMayHaveSucceeded) {
        super("Keycloak employee lifecycle operation failed: " + reason
                + (httpStatus == null ? "" : " (HTTP " + httpStatus + ")"));
        this.reason = reason;
        this.httpStatus = httpStatus;
        this.mutationMayHaveSucceeded = mutationMayHaveSucceeded;
    }

    public Reason reason() {
        return reason;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    /** The caller must account for possible remote effects before deciding whether to repeat a mutation. */
    public boolean mutationMayHaveSucceeded() {
        return mutationMayHaveSucceeded;
    }
}

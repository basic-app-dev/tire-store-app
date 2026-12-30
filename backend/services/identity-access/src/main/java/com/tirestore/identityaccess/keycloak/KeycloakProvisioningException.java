package com.tirestore.identityaccess.keycloak;

public final class KeycloakProvisioningException extends RuntimeException {

    public enum Reason {
        CONFLICT,
        REJECTED,
        AUTHENTICATION,
        PERMISSION,
        SERVER_ERROR,
        TIMEOUT,
        TRANSPORT,
        INVALID_RESPONSE,
        AMBIGUOUS_CORRELATION,
        INCOMPLETE_LOOKUP
    }

    private final Reason reason;
    private final Integer httpStatus;
    private final boolean creationMayHaveSucceeded;

    KeycloakProvisioningException(Reason reason, Integer httpStatus, boolean creationMayHaveSucceeded) {
        super("Keycloak employee provisioning failed: " + reason
                + (httpStatus == null ? "" : " (HTTP " + httpStatus + ")"));
        this.reason = reason;
        this.httpStatus = httpStatus;
        this.creationMayHaveSucceeded = creationMayHaveSucceeded;
    }

    public Reason reason() {
        return reason;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    /** The caller must reconcile by correlation before deciding whether to create again. */
    public boolean creationMayHaveSucceeded() {
        return creationMayHaveSucceeded;
    }
}

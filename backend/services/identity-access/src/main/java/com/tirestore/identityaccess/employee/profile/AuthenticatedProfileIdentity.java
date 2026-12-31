package com.tirestore.identityaccess.employee.profile;

/**
 * Identity supplied by a trusted application caller after authentication.
 * The production adapter must obtain the issuer, subject, and account class from the approved
 * delegated authentication context. That adapter is pending under TIRE-420.
 * Keep this type internal to application code and out of HTTP request binding.
 */
public record AuthenticatedProfileIdentity(String issuer, String subject, AccountClass accountClass) {

    public enum AccountClass {
        CUSTOMER,
        EMPLOYEE
    }
}

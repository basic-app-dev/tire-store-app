package com.tirestore.identityaccess.employee.authorization;

public final class EmployeeAuthorizationException extends RuntimeException {

    public enum Code {
        INVALID_INPUT,
        FORBIDDEN,
        EMPLOYEE_NOT_FOUND,
        ASSIGNMENT_NOT_FOUND,
        INVALID_TARGET_STATUS,
        CANNOT_DEACTIVATE_LAST_SUPER_ADMIN
    }

    private final Code code;

    EmployeeAuthorizationException(Code code) {
        super(code.name());
        this.code = code;
    }

    public static EmployeeAuthorizationException forbidden() {
        return new EmployeeAuthorizationException(Code.FORBIDDEN);
    }

    public Code getCode() {
        return code;
    }
}

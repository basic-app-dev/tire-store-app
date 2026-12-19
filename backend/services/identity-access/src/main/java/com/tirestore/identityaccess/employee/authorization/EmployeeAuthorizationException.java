package com.tirestore.identityaccess.employee.authorization;

public final class EmployeeAuthorizationException extends RuntimeException {

    public enum Code {
        INVALID_INPUT,
        FORBIDDEN,
        EMPLOYEE_NOT_FOUND,
        ASSIGNMENT_NOT_FOUND,
        INVALID_TARGET_STATUS
    }

    private final Code code;

    EmployeeAuthorizationException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code getCode() {
        return code;
    }
}

package com.tirestore.identityaccess.employee.role;

import jakarta.persistence.EnumeratedValue;

public enum GlobalRole {
    SUPER_ADMIN("super_admin");

    @EnumeratedValue
    private final String value;

    GlobalRole(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}

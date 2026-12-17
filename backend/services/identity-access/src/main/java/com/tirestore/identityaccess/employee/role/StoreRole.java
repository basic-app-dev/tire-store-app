package com.tirestore.identityaccess.employee.role;

import jakarta.persistence.EnumeratedValue;

public enum StoreRole {
    SHOP_WORKER("shop_worker"),
    STORE_MANAGER("store_manager");

    @EnumeratedValue
    private final String value;

    StoreRole(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}

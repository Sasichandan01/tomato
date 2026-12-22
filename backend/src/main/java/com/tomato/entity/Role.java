package com.tomato.entity;

public enum Role {
    CUSTOMER,
    RESTAURANT,
    RIDER,
    ADMIN;

    public String authority() {
        return "ROLE_" + name();
    }
}

package com.payroute.api.security;

public enum Role {
    MERCHANT,
    OPS,
    FINANCE,
    ADMIN;

    public String authority() {
        return "ROLE_" + name();
    }
}

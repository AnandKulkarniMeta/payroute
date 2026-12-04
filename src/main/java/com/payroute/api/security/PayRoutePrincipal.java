package com.payroute.api.security;

import java.util.UUID;

/**
 * Authenticated caller identity derived exclusively from JWT claims or X-API-Key lookup.
 */
public record PayRoutePrincipal(
        UUID merchantId,
        Role role,
        String actor
) {
    public boolean isMerchant() {
        return role == Role.MERCHANT;
    }
}

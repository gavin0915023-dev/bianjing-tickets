package com.scenic.ticketing.security;

import java.security.Principal;

public record AuthUser(
        Long userId,
        String username,
        String role
) implements Principal {

    @Override
    public String getName() {
        return username;
    }

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }

    public boolean isAuditorOrAdmin() {
        return "ADMIN".equals(role) || "AUDITOR".equals(role);
    }
}

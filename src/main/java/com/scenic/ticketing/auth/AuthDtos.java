package com.scenic.ticketing.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class AuthDtos {

    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank(message = "username is required")
            @Size(min = 3, max = 48, message = "username must be 3-48 chars")
            @Pattern(regexp = "^[a-zA-Z0-9_.-]+$", message = "username contains invalid characters")
            String username,

            @NotBlank(message = "password is required")
            @Size(min = 8, max = 72, message = "password must be 8-72 chars")
            String password,

            @Pattern(regexp = "^1[3-9]\\d{9}$", message = "invalid China mobile phone format")
            String phone,

            @Email(message = "invalid email format")
            @Size(max = 128)
            String email
    ) {}

    public record LoginRequest(
            @NotBlank(message = "username is required")
            @Size(max = 64)
            String username,

            @NotBlank(message = "password is required")
            @Size(max = 72)
            String password
    ) {}

    public record UserProfile(
            Long id,
            String username,
            String phoneMasked,
            String email,
            String role,
            String status,
            Instant createdAt
    ) {}

    public record AuthTokenResponse(
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            UserProfile user
    ) {}
}

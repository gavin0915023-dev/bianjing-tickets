package com.scenic.ticketing.security;

import com.scenic.ticketing.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
public class JwtService {

    private final SecretKey secretKey;
    private final long expirationSeconds;

    public JwtService(AppProperties properties) {
        String raw = properties.getSecurity().getJwtSecret();
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length < 32) {
            // Only reachable in test profile when strictSecretValidation=false
            raw = "test-only-ephemeral-jwt-secret-key-min-32-bytes-0123456789";
        }
        this.secretKey = Keys.hmacShaKeyFor(raw.getBytes(StandardCharsets.UTF_8));
        this.expirationSeconds = properties.getSecurity().getJwtExpirationSeconds();
    }

    public String issueToken(Long userId, String username, String role) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(expirationSeconds);
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(username)
                .claim("uid", userId)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .signWith(secretKey)
                .compact();
    }

    public Optional<AuthUser> parseToken(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            Number uidNum = claims.get("uid", Number.class);
            String role = claims.get("role", String.class);
            String username = claims.getSubject();
            if (uidNum == null || role == null || username == null) {
                return Optional.empty();
            }
            return Optional.of(new AuthUser(uidNum.longValue(), username, role));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    public long getExpirationSeconds() {
        return expirationSeconds;
    }
}

package com.scenic.ticketing.auth;

import com.scenic.ticketing.audit.AuditService;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.config.AppProperties;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.CryptoService;
import com.scenic.ticketing.security.JwtService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

@Service
public class AuthService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final CryptoService cryptoService;
    private final JwtService jwtService;
    private final AuditService auditService;
    private final AppProperties appProperties;

    public AuthService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       CryptoService cryptoService,
                       JwtService jwtService,
                       AuditService auditService,
                       AppProperties appProperties) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.cryptoService = cryptoService;
        this.jwtService = jwtService;
        this.auditService = auditService;
        this.appProperties = appProperties;
    }

    @Override
    public void run(ApplicationArguments args) {
        String adminUsername = appProperties.getSecurity().getAdminBootstrapUsername();
        String adminPassword = appProperties.getSecurity().getAdminBootstrapPassword();
        if (adminPassword == null || adminPassword.isBlank()) {
            return;
        }
        try {
            if (!userRepository.existsByUsername(adminUsername)) {
                UserEntity admin = new UserEntity();
                admin.setUsername(adminUsername);
                admin.setPasswordHash(passwordEncoder.encode(adminPassword));
                admin.setRole(UserRole.ADMIN.name());
                admin.setStatus("ACTIVE");
                admin.setCreatedAt(Instant.now());
                admin.setUpdatedAt(Instant.now());
                userRepository.save(admin);
                log.info("Bootstrapped initial ADMIN user '{}'", adminUsername);
            }
        } catch (DataIntegrityViolationException ignored) {
            // Concurrent startup across 3 replicas: another replica created the bootstrap admin first.
        }
    }

    @Transactional
    public AuthDtos.AuthTokenResponse register(AuthDtos.RegisterRequest request, String clientIp) {
        String username = request.username().trim();
        if (userRepository.existsByUsername(username)) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "Username already exists");
        }
        String phoneHash = request.phone() != null ? cryptoService.hmacIndex(request.phone()) : null;
        if (phoneHash != null && userRepository.existsByPhoneHash(phoneHash)) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "Phone number already registered");
        }

        UserEntity user = new UserEntity();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setPhoneHash(phoneHash);
        user.setPhoneEncrypted(cryptoService.encryptPii(request.phone()));
        user.setPhoneMasked(request.phone() != null ? cryptoService.maskPhone(request.phone()) : null);
        user.setEmail(request.email());
        user.setRole(UserRole.USER.name()); // Always force USER role on self-registration
        user.setStatus("ACTIVE");
        user.setCreatedAt(Instant.now());
        user.setUpdatedAt(Instant.now());

        user = userRepository.save(user);
        AuthUser authUser = new AuthUser(user.getId(), user.getUsername(), user.getRole());
        auditService.record(authUser, "USER_REGISTER", "USER", String.valueOf(user.getId()),
                "SUCCESS", clientIp, Map.of("username", user.getUsername()));

        return buildTokenResponse(user);
    }

    public AuthDtos.AuthTokenResponse login(AuthDtos.LoginRequest request, String clientIp) {
        UserEntity user = userRepository.findByUsername(request.username().trim())
                .orElseThrow(() -> {
                    auditService.record(null, "USER_LOGIN", "USER", request.username(),
                            "FAILURE", clientIp, Map.of("reason", "USER_NOT_FOUND"));
                    return new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid username or password");
                });

        if (!"ACTIVE".equals(user.getStatus())) {
            auditService.record(new AuthUser(user.getId(), user.getUsername(), user.getRole()),
                    "USER_LOGIN", "USER", String.valueOf(user.getId()), "FAILURE", clientIp,
                    Map.of("reason", "ACCOUNT_DISABLED"));
            throw new BusinessException(ErrorCode.FORBIDDEN, "Account is disabled");
        }

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            auditService.record(new AuthUser(user.getId(), user.getUsername(), user.getRole()),
                    "USER_LOGIN", "USER", String.valueOf(user.getId()), "FAILURE", clientIp,
                    Map.of("reason", "BAD_CREDENTIALS"));
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Invalid username or password");
        }

        auditService.record(new AuthUser(user.getId(), user.getUsername(), user.getRole()),
                "USER_LOGIN", "USER", String.valueOf(user.getId()), "SUCCESS", clientIp, Map.of());
        return buildTokenResponse(user);
    }

    public AuthDtos.UserProfile getProfile(Long userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "User not found"));
        return toProfile(user);
    }

    private AuthDtos.AuthTokenResponse buildTokenResponse(UserEntity user) {
        String token = jwtService.issueToken(user.getId(), user.getUsername(), user.getRole());
        return new AuthDtos.AuthTokenResponse(token, "Bearer", jwtService.getExpirationSeconds(), toProfile(user));
    }

    public AuthDtos.UserProfile toProfile(UserEntity user) {
        return new AuthDtos.UserProfile(
                user.getId(),
                user.getUsername(),
                user.getPhoneMasked(),
                user.getEmail(),
                user.getRole(),
                user.getStatus(),
                user.getCreatedAt()
        );
    }
}

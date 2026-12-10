package com.scenic.ticketing.auth;

import com.scenic.ticketing.common.api.ApiResponse;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.RateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<AuthDtos.AuthTokenResponse>> register(
            @Valid @RequestBody AuthDtos.RegisterRequest request,
            HttpServletRequest httpRequest) {
        var result = authService.register(request, RateLimitFilter.extractClientIp(httpRequest));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(result));
    }

    @PostMapping("/login")
    public ApiResponse<AuthDtos.AuthTokenResponse> login(
            @Valid @RequestBody AuthDtos.LoginRequest request,
            HttpServletRequest httpRequest) {
        var result = authService.login(request, RateLimitFilter.extractClientIp(httpRequest));
        return ApiResponse.ok(result);
    }

    @GetMapping("/me")
    public ApiResponse<AuthDtos.UserProfile> me(@AuthenticationPrincipal AuthUser authUser) {
        return ApiResponse.ok(authService.getProfile(authUser.userId()));
    }
}

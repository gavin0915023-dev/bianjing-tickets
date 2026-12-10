package com.scenic.ticketing.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.common.api.ApiResponse;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.config.AppProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final StringRedisTemplate redisTemplate;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final DefaultRedisScript<List> rateLimitScript;
    private final Counter rejectedCounter;
    private final ConcurrentHashMap<String, LocalBucket> fallbackBuckets = new ConcurrentHashMap<>();

    public RateLimitFilter(StringRedisTemplate redisTemplate,
                           AppProperties properties,
                           ObjectMapper objectMapper,
                           MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.rateLimitScript = new DefaultRedisScript<>();
        this.rateLimitScript.setLocation(new ClassPathResource("lua/rate_limit.lua"));
        this.rateLimitScript.setResultType(List.class);
        this.rejectedCounter = Counter.builder("ticketing.ratelimit.rejected")
                .description("Requests rejected by distributed rate limiter")
                .register(meterRegistry);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/swagger-ui")
                || path.equals("/api/v1/payments/callback"); // Payment gateway webhooks use HMAC + nonce verification
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!properties.getRateLimit().isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        var rl = properties.getRateLimit();
        String path = request.getRequestURI();
        String method = request.getMethod();
        String clientIp = extractClientIp(request);

        String bucketKey;
        double rate;
        int burst;

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser authUser) {
            boolean isWrite = !"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method);
            if (isWrite) {
                bucketKey = "rl:w:u:" + authUser.userId();
                rate = rl.getWritePerUserRps();
                burst = rl.getWritePerUserBurst();
            } else {
                bucketKey = "rl:r:u:" + authUser.userId();
                rate = rl.getReadPerUserRps();
                burst = rl.getReadPerUserBurst();
            }
        } else if (path.startsWith("/api/v1/auth/")) {
            String targetHint = request.getHeader("X-RateLimit-Subject");
            String suffix = (targetHint != null && !targetHint.isBlank() && targetHint.length() <= 64)
                    ? clientIp + ":" + targetHint
                    : clientIp;
            bucketKey = "rl:auth:" + suffix;
            rate = rl.getAuthPerIpUserRps();
            burst = rl.getAuthPerIpUserBurst();
        } else {
            bucketKey = "rl:pub:" + clientIp;
            rate = rl.getPublicPerIpRps();
            burst = rl.getPublicPerIpBurst();
        }

        boolean allowed = checkAllowed(bucketKey, burst, rate);
        if (!allowed) {
            rejectedCounter.increment();
            response.setStatus(ErrorCode.RATE_LIMITED.getHttpStatus().value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setHeader("Retry-After", "1");
            objectMapper.writeValue(response.getWriter(),
                    ApiResponse.error(ErrorCode.RATE_LIMITED.getCode(), "Too many requests, please slow down"));
            return;
        }

        filterChain.doFilter(request, response);
    }

    @SuppressWarnings("unchecked")
    private boolean checkAllowed(String key, int burst, double rate) {
        long nowMs = System.currentTimeMillis();
        try {
            List<Object> result = redisTemplate.execute(
                    rateLimitScript,
                    List.of(key),
                    String.valueOf(burst),
                    String.valueOf(rate),
                    String.valueOf(nowMs),
                    "1",
                    "60"
            );
            if (result != null && !result.isEmpty()) {
                long flag = Long.parseLong(String.valueOf(result.get(0)));
                return flag == 1L;
            }
            return true;
        } catch (Exception ex) {
            log.debug("Redis rate limiter unavailable, using local fallback bucket: {}", ex.getMessage());
            LocalBucket bucket = fallbackBuckets.computeIfAbsent(key, k -> new LocalBucket(burst, nowMs));
            if (fallbackBuckets.size() > 20000) {
                fallbackBuckets.clear();
            }
            return bucket.tryConsume(burst, rate, nowMs);
        }
    }

    public static String extractClientIp(HttpServletRequest request) {
        // Prefer X-Real-IP overwritten by trusted edge Nginx ($remote_addr) to prevent XFF spoofing
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int lastComma = xff.lastIndexOf(',');
            return (lastComma >= 0 ? xff.substring(lastComma + 1) : xff).trim();
        }
        return request.getRemoteAddr();
    }

    private static final class LocalBucket {
        private double tokens;
        private long lastMs;

        LocalBucket(double initialTokens, long nowMs) {
            this.tokens = initialTokens;
            this.lastMs = nowMs;
        }

        synchronized boolean tryConsume(int capacity, double rate, long nowMs) {
            double elapsedSec = Math.max(0.0, (nowMs - lastMs) / 1000.0);
            tokens = Math.min(capacity, tokens + elapsedSec * rate);
            lastMs = nowMs;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}

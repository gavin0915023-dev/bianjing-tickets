package com.scenic.ticketing.security;

import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.config.AppProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anti-replay protection using timestamp freshness window + single-use nonce in Redis
 * (with local fallback map during brief Redis outages).
 */
@Service
public class ReplayProtectionService {

    private final StringRedisTemplate redisTemplate;
    private final long windowSeconds;
    private final ConcurrentHashMap<String, Long> localFallbackNonces = new ConcurrentHashMap<>();

    public ReplayProtectionService(StringRedisTemplate redisTemplate, AppProperties properties) {
        this.redisTemplate = redisTemplate;
        this.windowSeconds = properties.getSecurity().getReplayWindowSeconds();
    }

    public void validateAndConsumeNonce(String scope, String timestampHeader, String nonceHeader) {
        if (timestampHeader == null || timestampHeader.isBlank() || nonceHeader == null || nonceHeader.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_SIGNATURE, "Missing anti-replay timestamp or nonce header");
        }
        if (nonceHeader.length() > 128) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Nonce too long");
        }
        long tsSeconds;
        try {
            tsSeconds = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException ex) {
            throw new BusinessException(ErrorCode.INVALID_SIGNATURE, "Invalid timestamp format");
        }
        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - tsSeconds) > windowSeconds) {
            throw new BusinessException(ErrorCode.REPLAY_DETECTED, "Request timestamp outside allowed replay window");
        }

        String key = "nonce:" + scope + ":" + nonceHeader.trim();
        long ttlSeconds = Math.max(windowSeconds * 2, 600);
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(ttlSeconds));
            if (Boolean.FALSE.equals(acquired)) {
                throw new BusinessException(ErrorCode.REPLAY_DETECTED, "Duplicate nonce detected (possible replay attack)");
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception redisDown) {
            long expiresAt = nowSeconds + ttlSeconds;
            Long existing = localFallbackNonces.putIfAbsent(key, expiresAt);
            if (existing != null && existing > nowSeconds) {
                throw new BusinessException(ErrorCode.REPLAY_DETECTED, "Duplicate nonce detected");
            }
            if (localFallbackNonces.size() > 10000) {
                localFallbackNonces.entrySet().removeIf(e -> e.getValue() < nowSeconds);
            }
        }
    }
}

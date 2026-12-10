package com.scenic.ticketing.inventory;

import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Atomic Redis stock coordinator backed by Lua scripts.
 * MySQL remains the final source of truth; Redis accelerates hot flash-sale admission
 * and supports safe warming, rollback, capped restoration, and orphan detection.
 */
@Service
public class RedisStockService {

    private static final Logger log = LoggerFactory.getLogger(RedisStockService.class);

    public static final String STOCK_KEY_PREFIX = "stock:session:";
    public static final String IDEM_KEY_PREFIX = "idem:order:";
    public static final String PENDING_KEY_PREFIX = "resv:pending:";
    public static final String ZSET_KEY_PREFIX = "resv:session_zset:";
    public static final String ORDER_STATUS_PREFIX = "order:status:";

    private final StringRedisTemplate redisTemplate;
    private final TicketSessionRepository sessionRepository;
    private final DefaultRedisScript<List> rushReserveScript;
    private final DefaultRedisScript<Long> rushRollbackScript;
    private final DefaultRedisScript<Long> stockRestoreCappedScript;

    public RedisStockService(StringRedisTemplate redisTemplate, TicketSessionRepository sessionRepository) {
        this.redisTemplate = redisTemplate;
        this.sessionRepository = sessionRepository;

        this.rushReserveScript = new DefaultRedisScript<>();
        this.rushReserveScript.setLocation(new ClassPathResource("lua/rush_reserve.lua"));
        this.rushReserveScript.setResultType(List.class);

        this.rushRollbackScript = new DefaultRedisScript<>();
        this.rushRollbackScript.setLocation(new ClassPathResource("lua/rush_rollback.lua"));
        this.rushRollbackScript.setResultType(Long.class);

        this.stockRestoreCappedScript = new DefaultRedisScript<>();
        this.stockRestoreCappedScript.setLocation(new ClassPathResource("lua/stock_restore_capped.lua"));
        this.stockRestoreCappedScript.setResultType(Long.class);
    }

    public record ReserveResult(int statusCode, String payload) {
        public boolean isReserved() { return statusCode == 1; }
        public boolean isIdempotentHit() { return statusCode == 2; }
        public boolean isSoldOut() { return statusCode == -1; }
        public boolean isCacheMiss() { return statusCode == -2; }
    }

    public String stockKey(Long sessionId) { return STOCK_KEY_PREFIX + sessionId; }
    public String idemKey(Long userId, String idempotencyKey) { return IDEM_KEY_PREFIX + userId + ":" + idempotencyKey; }
    public String pendingKey(String reservationToken) { return PENDING_KEY_PREFIX + reservationToken; }
    public String zsetKey(Long sessionId) { return ZSET_KEY_PREFIX + sessionId; }
    public String orderStatusKey(String orderNo) { return ORDER_STATUS_PREFIX + orderNo; }
    public String zsetMember(String reservationToken, int quantity) { return reservationToken + ":" + quantity; }

    @SuppressWarnings("unchecked")
    public ReserveResult tryRushReserve(Long sessionId, Long userId, String idempotencyKey,
                                        String reservationToken, int quantity,
                                        String idemPayload, String pendingPayload) {
        List<String> keys = List.of(
                stockKey(sessionId),
                idemKey(userId, idempotencyKey),
                pendingKey(reservationToken),
                zsetKey(sessionId)
        );
        String member = zsetMember(reservationToken, quantity);
        String nowMs = String.valueOf(System.currentTimeMillis());

        ReserveResult result = executeReserve(keys, quantity, idemPayload, pendingPayload, member, nowMs);
        if (result.isCacheMiss()) {
            warmSessionStockFromDb(sessionId);
            result = executeReserve(keys, quantity, idemPayload, pendingPayload, member, nowMs);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private ReserveResult executeReserve(List<String> keys, int quantity, String idemPayload,
                                         String pendingPayload, String member, String nowMs) {
        List<Object> raw = redisTemplate.execute(
                rushReserveScript,
                keys,
                String.valueOf(quantity),
                idemPayload,
                pendingPayload,
                member,
                nowMs,
                "3600",
                "1800"
        );
        if (raw == null || raw.size() < 2) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Redis reservation script returned empty result");
        }
        int status = Integer.parseInt(String.valueOf(raw.get(0)));
        String val = String.valueOf(raw.get(1));
        return new ReserveResult(status, val);
    }

    public int warmSessionStockFromDb(Long sessionId) {
        String lockKey = "lock:warm:session:" + sessionId;
        Boolean locked = redisTemplate.opsForValue().setIfAbsent(lockKey, "1", Duration.ofSeconds(5));
        if (Boolean.TRUE.equals(locked)) {
            try {
                return forceWarmFromDbInternal(sessionId);
            } finally {
                redisTemplate.delete(lockKey);
            }
        } else {
            // Brief backoff wait for the warming winner
            for (int i = 0; i < 10; i++) {
                String val = redisTemplate.opsForValue().get(stockKey(sessionId));
                if (val != null) {
                    return Integer.parseInt(val);
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return forceWarmFromDbInternal(sessionId);
        }
    }

    public int forceWarmFromDbInternal(Long sessionId) {
        TicketSessionEntity session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Ticket session not found: " + sessionId));
        if (!"ON_SALE".equals(session.getSaleStatus())) {
            redisTemplate.opsForValue().set(stockKey(sessionId), "0", Duration.ofHours(2));
            return 0;
        }
        int inFlight = countInFlightQuantity(sessionId);
        int effectiveStock = Math.max(0, session.getAvailableStock() - inFlight);
        redisTemplate.opsForValue().set(stockKey(sessionId), String.valueOf(effectiveStock), Duration.ofHours(6));
        return effectiveStock;
    }

    public void forceSetStock(Long sessionId, int stock) {
        try {
            redisTemplate.opsForValue().set(stockKey(sessionId), String.valueOf(Math.max(0, stock)), Duration.ofHours(6));
        } catch (Exception ex) {
            log.warn("Failed to sync Redis stock for session {}: {}", sessionId, ex.getMessage());
        }
    }

    public long rollbackReservation(Long sessionId, Long userId, String idempotencyKey,
                                    String reservationToken, int quantity, int totalStockCap) {
        try {
            String ik = (userId != null && idempotencyKey != null) ? idemKey(userId, idempotencyKey) : "";
            Long res = redisTemplate.execute(
                    rushRollbackScript,
                    List.of(stockKey(sessionId), ik, pendingKey(reservationToken), zsetKey(sessionId)),
                    String.valueOf(quantity),
                    zsetMember(reservationToken, quantity),
                    String.valueOf(totalStockCap)
            );
            return res != null ? res : 0L;
        } catch (Exception ex) {
            log.error("Failed to rollback Redis reservation token={} session={}: {}", reservationToken, sessionId, ex.getMessage());
            return 0L;
        }
    }

    public void markReservationPersisted(Long sessionId, String reservationToken, int quantity) {
        try {
            redisTemplate.opsForZSet().remove(zsetKey(sessionId), zsetMember(reservationToken, quantity));
            redisTemplate.delete(pendingKey(reservationToken));
        } catch (Exception ex) {
            log.warn("Non-fatal error clearing pending Redis marker token={}: {}", reservationToken, ex.getMessage());
        }
    }

    public void restoreStockCapped(Long sessionId, int quantity, int totalStockCap) {
        try {
            redisTemplate.execute(
                    stockRestoreCappedScript,
                    List.of(stockKey(sessionId)),
                    String.valueOf(quantity),
                    String.valueOf(totalStockCap)
            );
        } catch (Exception ex) {
            log.warn("Failed to restore Redis stock for session {}: {}", sessionId, ex.getMessage());
        }
    }

    public int countInFlightQuantity(Long sessionId) {
        try {
            Set<String> members = redisTemplate.opsForZSet().range(zsetKey(sessionId), 0, -1);
            if (members == null || members.isEmpty()) {
                return 0;
            }
            int sum = 0;
            for (String m : members) {
                int idx = m.lastIndexOf(':');
                if (idx > 0 && idx + 1 < m.length()) {
                    sum += Integer.parseInt(m.substring(idx + 1));
                }
            }
            return sum;
        } catch (Exception ex) {
            return 0;
        }
    }

    public Set<String> findExpiredInFlightMembers(Long sessionId, long cutoffEpochMs) {
        try {
            return redisTemplate.opsForZSet().rangeByScore(zsetKey(sessionId), Double.NEGATIVE_INFINITY, cutoffEpochMs);
        } catch (Exception ex) {
            return Set.of();
        }
    }

    public Integer getCachedStock(Long sessionId) {
        try {
            String val = redisTemplate.opsForValue().get(stockKey(sessionId));
            return val != null ? Integer.parseInt(val) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    public Map<Long, Integer> getCachedStocksBatch(List<Long> sessionIds) {
        Map<Long, Integer> map = new HashMap<>();
        if (sessionIds == null || sessionIds.isEmpty()) {
            return map;
        }
        try {
            List<String> keys = new ArrayList<>(sessionIds.size());
            for (Long id : sessionIds) {
                keys.add(stockKey(id));
            }
            List<String> values = redisTemplate.opsForValue().multiGet(keys);
            if (values != null) {
                for (int i = 0; i < sessionIds.size() && i < values.size(); i++) {
                    String v = values.get(i);
                    if (v != null) {
                        map.put(sessionIds.get(i), Integer.parseInt(v));
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Redis multiGet stock fallback to MySQL: {}", ex.getMessage());
        }
        return map;
    }

    public void cacheOrderStatus(String orderNo, String statusJson) {
        try {
            redisTemplate.opsForValue().set(orderStatusKey(orderNo), statusJson, Duration.ofMinutes(15));
        } catch (Exception ignored) {
        }
    }

    public String getCachedOrderStatus(String orderNo) {
        try {
            return redisTemplate.opsForValue().get(orderStatusKey(orderNo));
        } catch (Exception ex) {
            return null;
        }
    }

    public void evictOrderStatus(String orderNo) {
        try {
            redisTemplate.delete(orderStatusKey(orderNo));
        } catch (Exception ignored) {
        }
    }
}

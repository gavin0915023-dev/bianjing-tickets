package com.scenic.ticketing.reconciliation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.id.SnowflakeIdGenerator;
import com.scenic.ticketing.config.AppProperties;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.monitoring.AlertService;
import com.scenic.ticketing.order.OrderLifecycleService;
import com.scenic.ticketing.order.TicketOrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Automated cross-store (Redis <-> RabbitMQ <-> MySQL) inventory & financial reconciliation engine.
 * Detects and automatically repairs cache drift, orphan in-flight reservations, overdue pending orders,
 * and flags any order/payment/refund/stock-ledger invariant violations.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private final TicketSessionRepository sessionRepository;
    private final TicketOrderRepository orderRepository;
    private final OrderLifecycleService orderLifecycleService;
    private final RedisStockService redisStockService;
    private final ReconciliationRunRepository runRepository;
    private final ReconciliationIssueRepository issueRepository;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final SnowflakeIdGenerator idGenerator;
    private final AlertService alertService;
    private final AppProperties appProperties;
    private final ObjectMapper objectMapper;

    public ReconciliationService(TicketSessionRepository sessionRepository,
                                 TicketOrderRepository orderRepository,
                                 OrderLifecycleService orderLifecycleService,
                                 RedisStockService redisStockService,
                                 ReconciliationRunRepository runRepository,
                                 ReconciliationIssueRepository issueRepository,
                                 JdbcTemplate jdbcTemplate,
                                 StringRedisTemplate redisTemplate,
                                 SnowflakeIdGenerator idGenerator,
                                 AlertService alertService,
                                 AppProperties appProperties,
                                 ObjectMapper objectMapper) {
        this.sessionRepository = sessionRepository;
        this.orderRepository = orderRepository;
        this.orderLifecycleService = orderLifecycleService;
        this.redisStockService = redisStockService;
        this.runRepository = runRepository;
        this.issueRepository = issueRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.idGenerator = idGenerator;
        this.alertService = alertService;
        this.appProperties = appProperties;
        this.objectMapper = objectMapper;
    }

    public record ReconciliationReport(
            String runNo,
            String triggerType,
            String status,
            int sessionsChecked,
            long ordersChecked,
            int issuesFound,
            int issuesRepaired,
            List<Map<String, Object>> issues,
            Instant startedAt,
            Instant finishedAt
    ) {}

    @Scheduled(fixedDelayString = "${app.scheduling.reconciliation-ms:60000}")
    public void scheduledReconcile() {
        String lockKey = "lock:reconciliation:scheduled";
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, appProperties.getInstanceId(), Duration.ofSeconds(50));
            if (!Boolean.TRUE.equals(acquired)) {
                return;
            }
            runReconciliation("SCHEDULED", true);
        } catch (Exception ex) {
            log.debug("Scheduled reconciliation skipped: {}", ex.getMessage());
        }
    }

    public ReconciliationReport runReconciliation(String triggerType, boolean autoRepair) {
        Instant startedAt = Instant.now();
        String runNo = idGenerator.nextPrefixed("REC");
        List<ReconciliationIssueEntity> foundIssues = new ArrayList<>();
        List<Map<String, Object>> issueViews = new ArrayList<>();
        int repairedCount = 0;

        // 1. Check active & near-term sessions (DB conservation, DB orders sum vs session counters, Redis vs DB drift, orphan reservations)
        LocalDate fromDate = LocalDate.now().minusDays(1);
        LocalDate toDate = LocalDate.now().plusDays(30);
        List<TicketSessionEntity> sessions = sessionRepository.findByVisitDateBetweenOrderByVisitDateAscStartTimeAsc(fromDate, toDate);
        long orphanCutoffMs = System.currentTimeMillis() - appProperties.getOrder().getOrphanReservationAgeSeconds() * 1000L;

        for (TicketSessionEntity s : sessions) {
            // 1a. Mathematical conservation invariant: available + reserved + sold == total
            int sum = s.getAvailableStock() + s.getReservedStock() + s.getSoldStock();
            if (sum != s.getTotalStock() || s.getAvailableStock() < 0 || s.getReservedStock() < 0 || s.getSoldStock() < 0) {
                repairedCount += recordIssue(runNo, foundIssues, issueViews,
                        "SESSION_STOCK_CONSERVATION_VIOLATION", "CRITICAL", "TICKET_SESSION",
                        String.valueOf(s.getId()), false,
                        Map.of("total", s.getTotalStock(), "available", s.getAvailableStock(),
                                "reserved", s.getReservedStock(), "sold", s.getSoldStock()));
            }

            // 1b. Sweep orphan Redis in-flight reservations (e.g., app crashed between Redis Lua & RabbitMQ publish)
            Set<String> staleMembers = redisStockService.findExpiredInFlightMembers(s.getId(), orphanCutoffMs);
            for (String member : staleMembers) {
                int idx = member.lastIndexOf(':');
                if (idx <= 0) continue;
                String token = member.substring(0, idx);
                int qty = Integer.parseInt(member.substring(idx + 1));
                boolean existsInDb = orderRepository.existsByReservationToken(token);
                boolean repaired = false;
                if (existsInDb) {
                    if (autoRepair) {
                        redisStockService.markReservationPersisted(s.getId(), token, qty);
                        repaired = true;
                    }
                    repairedCount += recordIssue(runNo, foundIssues, issueViews,
                            "STALE_REDIS_INFLIGHT_MARKER", "LOW", "RESERVATION", token, repaired,
                            Map.of("sessionId", s.getId(), "quantity", qty));
                } else {
                    if (autoRepair) {
                        redisStockService.rollbackReservation(s.getId(), null, null, token, qty, s.getTotalStock());
                        repaired = true;
                    }
                    repairedCount += recordIssue(runNo, foundIssues, issueViews,
                            "ORPHAN_REDIS_RESERVATION", "MEDIUM", "RESERVATION", token, repaired,
                            Map.of("sessionId", s.getId(), "quantity", qty, "action", repaired ? "ROLLED_BACK_REDIS_STOCK" : "DETECTED_ONLY"));
                }
            }

            // 1c. Compare MySQL ticket_orders sums against ticket_sessions reserved/sold
            long dbPendingQty = orderRepository.sumQuantityBySessionIdAndStatus(s.getId(), "PENDING_PAYMENT");
            long dbSoldQty = orderRepository.sumSoldQuantityBySessionId(s.getId());
            if (dbPendingQty != s.getReservedStock() || dbSoldQty != s.getSoldStock()) {
                repairedCount += recordIssue(runNo, foundIssues, issueViews,
                        "SESSION_VS_ORDERS_MISMATCH", "HIGH", "TICKET_SESSION", String.valueOf(s.getId()), false,
                        Map.of("sessionReserved", s.getReservedStock(), "ordersPendingQty", dbPendingQty,
                                "sessionSold", s.getSoldStock(), "ordersSoldQty", dbSoldQty));
            }

            // 1d. Compare Redis cached stock vs MySQL authoritative available_stock - activeInFlight
            if ("ON_SALE".equals(s.getSaleStatus())) {
                Integer cachedStock = redisStockService.getCachedStock(s.getId());
                int activeInFlight = redisStockService.countInFlightQuantity(s.getId());
                int expectedRedis = Math.max(0, s.getAvailableStock() - activeInFlight);
                if (cachedStock != null && cachedStock != expectedRedis) {
                    boolean repaired = false;
                    if (autoRepair) {
                        redisStockService.forceSetStock(s.getId(), expectedRedis);
                        repaired = true;
                    }
                    repairedCount += recordIssue(runNo, foundIssues, issueViews,
                            "REDIS_MYSQL_STOCK_DRIFT", "MEDIUM", "TICKET_SESSION", String.valueOf(s.getId()), repaired,
                            Map.of("redisStockBefore", cachedStock, "dbAvailableStock", s.getAvailableStock(),
                                    "inFlightQty", activeInFlight, "expectedRedisStock", expectedRedis));
                }
            }
        }

        // 2. Sweep overdue PENDING_PAYMENT orders (safety net against lost MQ delayed messages)
        List<String> overdueOrders = orderRepository.findExpiredPendingOrderNos(Instant.now(), 500);
        for (String orderNo : overdueOrders) {
            boolean repaired = autoRepair && orderLifecycleService.expireOrderIfPending(orderNo);
            repairedCount += recordIssue(runNo, foundIssues, issueViews,
                    "OVERDUE_PENDING_ORDER", "MEDIUM", "TICKET_ORDER", orderNo, repaired,
                    Map.of("action", repaired ? "EXPIRED_AND_RELEASED_STOCK" : "DETECTED_ONLY"));
        }

        // 3. Financial ledger checks (Order <-> Payment <-> Refund) for recent 7 days (indexed)
        List<Map<String, Object>> paidWithoutPayment = jdbcTemplate.queryForList("""
                SELECT o.order_no, o.total_amount_cents, o.paid_amount_cents
                FROM ticket_orders o
                LEFT JOIN payment_transactions p ON p.order_no = o.order_no AND p.status = 'SUCCESS'
                WHERE o.status IN ('PAID', 'REFUND_PENDING', 'REFUNDED')
                  AND o.created_at >= NOW() - INTERVAL 7 DAY
                  AND p.id IS NULL
                LIMIT 100
                """);
        for (Map<String, Object> row : paidWithoutPayment) {
            repairedCount += recordIssue(runNo, foundIssues, issueViews,
                    "PAID_ORDER_MISSING_PAYMENT_LEDGER", "CRITICAL", "TICKET_ORDER",
                    String.valueOf(row.get("order_no")), false, row);
        }

        List<Map<String, Object>> paymentOnClosedOrder = jdbcTemplate.queryForList("""
                SELECT p.payment_no, p.order_no, p.amount_cents, o.status AS order_status
                FROM payment_transactions p
                JOIN ticket_orders o ON o.order_no = p.order_no
                WHERE p.status = 'SUCCESS'
                  AND p.created_at >= NOW() - INTERVAL 7 DAY
                  AND o.status NOT IN ('PAID', 'REFUND_PENDING', 'REFUNDED')
                LIMIT 100
                """);
        for (Map<String, Object> row : paymentOnClosedOrder) {
            repairedCount += recordIssue(runNo, foundIssues, issueViews,
                    "SUCCESS_PAYMENT_ON_UNPAID_ORDER", "CRITICAL", "PAYMENT",
                    String.valueOf(row.get("payment_no")), false, row);
        }

        List<Map<String, Object>> refundedWithoutRecord = jdbcTemplate.queryForList("""
                SELECT o.order_no, o.refunded_amount_cents
                FROM ticket_orders o
                LEFT JOIN refund_records r ON r.order_no = o.order_no AND r.status = 'SUCCESS'
                WHERE o.status = 'REFUNDED'
                  AND o.created_at >= NOW() - INTERVAL 7 DAY
                  AND r.id IS NULL
                LIMIT 100
                """);
        for (Map<String, Object> row : refundedWithoutRecord) {
            repairedCount += recordIssue(runNo, foundIssues, issueViews,
                    "REFUNDED_ORDER_MISSING_REFUND_LEDGER", "CRITICAL", "TICKET_ORDER",
                    String.valueOf(row.get("order_no")), false, row);
        }

        List<Map<String, Object>> amountMismatch = jdbcTemplate.queryForList("""
                SELECT o.order_no, o.paid_amount_cents, p.amount_cents AS payment_amount_cents
                FROM ticket_orders o
                JOIN payment_transactions p ON p.order_no = o.order_no AND p.status = 'SUCCESS'
                WHERE o.created_at >= NOW() - INTERVAL 7 DAY
                  AND o.paid_amount_cents <> p.amount_cents
                LIMIT 100
                """);
        for (Map<String, Object> row : amountMismatch) {
            repairedCount += recordIssue(runNo, foundIssues, issueViews,
                    "ORDER_PAYMENT_AMOUNT_MISMATCH", "CRITICAL", "TICKET_ORDER",
                    String.valueOf(row.get("order_no")), false, row);
        }

        long ordersChecked = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ticket_orders WHERE created_at >= NOW() - INTERVAL 7 DAY", Long.class);

        Instant finishedAt = Instant.now();
        String status = foundIssues.isEmpty() ? "CLEAN" : (repairedCount == foundIssues.size() ? "REPAIRED" : "ISSUES_OPEN");

        ReconciliationRunEntity run = new ReconciliationRunEntity();
        run.setRunNo(runNo);
        run.setTriggerType(triggerType);
        run.setStatus(status);
        run.setSessionsChecked(sessions.size());
        run.setOrdersChecked(ordersChecked);
        run.setIssuesFound(foundIssues.size());
        run.setIssuesRepaired(repairedCount);
        run.setStartedAt(startedAt);
        run.setFinishedAt(finishedAt);
        try {
            run.setSummaryJson(objectMapper.writeValueAsString(Map.of(
                    "sessionsChecked", sessions.size(),
                    "ordersChecked", ordersChecked,
                    "issuesFound", foundIssues.size(),
                    "issuesRepaired", repairedCount
            )));
        } catch (Exception ignored) {
        }
        runRepository.save(run);
        if (!foundIssues.isEmpty()) {
            issueRepository.saveAll(foundIssues);
            long unresolved = foundIssues.size() - repairedCount;
            if (unresolved > 0) {
                alertService.raiseAlert("RECONCILIATION_UNRESOLVED_ISSUES", "CRITICAL",
                        "Reconciliation detected unresolved data inconsistencies",
                        Map.of("runNo", runNo, "unresolvedCount", unresolved, "totalIssues", foundIssues.size()));
            }
        }

        return new ReconciliationReport(
                runNo, triggerType, status, sessions.size(), ordersChecked,
                foundIssues.size(), repairedCount, issueViews, startedAt, finishedAt
        );
    }

    private int recordIssue(String runNo,
                            List<ReconciliationIssueEntity> entities,
                            List<Map<String, Object>> views,
                            String issueType,
                            String severity,
                            String resourceType,
                            String resourceId,
                            boolean repaired,
                            Map<String, Object> detail) {
        ReconciliationIssueEntity e = new ReconciliationIssueEntity();
        e.setRunNo(runNo);
        e.setIssueType(issueType);
        e.setSeverity(severity);
        e.setResourceType(resourceType);
        e.setResourceId(resourceId);
        e.setRepaired(repaired);
        try {
            e.setDetailJson(objectMapper.writeValueAsString(detail));
        } catch (Exception ignored) {
        }
        entities.add(e);

        Map<String, Object> view = new HashMap<>();
        view.put("issueType", issueType);
        view.put("severity", severity);
        view.put("resourceType", resourceType);
        view.put("resourceId", resourceId);
        view.put("repaired", repaired);
        view.put("detail", detail);
        views.add(view);
        return repaired ? 1 : 0;
    }
}

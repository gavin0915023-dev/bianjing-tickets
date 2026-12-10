package com.scenic.ticketing.admin;

import com.scenic.ticketing.audit.AuditLogEntity;
import com.scenic.ticketing.audit.AuditLogRepository;
import com.scenic.ticketing.audit.AuditService;
import com.scenic.ticketing.auth.UserEntity;
import com.scenic.ticketing.auth.UserRepository;
import com.scenic.ticketing.catalog.CatalogDtos;
import com.scenic.ticketing.catalog.CatalogService;
import com.scenic.ticketing.catalog.DynamicPricingService;
import com.scenic.ticketing.catalog.PricingRuleEntity;
import com.scenic.ticketing.catalog.PricingRuleRepository;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.api.ApiResponse;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.api.PageResult;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.common.id.SnowflakeIdGenerator;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.inventory.StockLedgerEntity;
import com.scenic.ticketing.inventory.StockLedgerRepository;
import com.scenic.ticketing.monitoring.AlertEventEntity;
import com.scenic.ticketing.monitoring.AlertEventRepository;
import com.scenic.ticketing.monitoring.AlertService;
import com.scenic.ticketing.monitoring.SystemMonitorJob;
import com.scenic.ticketing.reconciliation.ReconciliationIssueEntity;
import com.scenic.ticketing.reconciliation.ReconciliationIssueRepository;
import com.scenic.ticketing.reconciliation.ReconciliationRunEntity;
import com.scenic.ticketing.reconciliation.ReconciliationRunRepository;
import com.scenic.ticketing.reconciliation.ReconciliationService;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.RateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private final TicketSessionRepository sessionRepository;
    private final PricingRuleRepository pricingRuleRepository;
    private final StockLedgerRepository stockLedgerRepository;
    private final UserRepository userRepository;
    private final AuditLogRepository auditLogRepository;
    private final AlertEventRepository alertEventRepository;
    private final ReconciliationRunRepository reconRunRepository;
    private final ReconciliationIssueRepository reconIssueRepository;
    private final CatalogService catalogService;
    private final DynamicPricingService dynamicPricingService;
    private final RedisStockService redisStockService;
    private final ReconciliationService reconciliationService;
    private final AuditService auditService;
    private final AlertService alertService;
    private final SystemMonitorJob systemMonitorJob;
    private final SnowflakeIdGenerator idGenerator;

    public AdminController(TicketSessionRepository sessionRepository,
                           PricingRuleRepository pricingRuleRepository,
                           StockLedgerRepository stockLedgerRepository,
                           UserRepository userRepository,
                           AuditLogRepository auditLogRepository,
                           AlertEventRepository alertEventRepository,
                           ReconciliationRunRepository reconRunRepository,
                           ReconciliationIssueRepository reconIssueRepository,
                           CatalogService catalogService,
                           DynamicPricingService dynamicPricingService,
                           RedisStockService redisStockService,
                           ReconciliationService reconciliationService,
                           AuditService auditService,
                           AlertService alertService,
                           SystemMonitorJob systemMonitorJob,
                           SnowflakeIdGenerator idGenerator) {
        this.sessionRepository = sessionRepository;
        this.pricingRuleRepository = pricingRuleRepository;
        this.stockLedgerRepository = stockLedgerRepository;
        this.userRepository = userRepository;
        this.auditLogRepository = auditLogRepository;
        this.alertEventRepository = alertEventRepository;
        this.reconRunRepository = reconRunRepository;
        this.reconIssueRepository = reconIssueRepository;
        this.catalogService = catalogService;
        this.dynamicPricingService = dynamicPricingService;
        this.redisStockService = redisStockService;
        this.reconciliationService = reconciliationService;
        this.auditService = auditService;
        this.alertService = alertService;
        this.systemMonitorJob = systemMonitorJob;
        this.idGenerator = idGenerator;
    }

    @PostMapping("/sessions")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ResponseEntity<ApiResponse<CatalogDtos.SessionView>> createSession(
            @AuthenticationPrincipal AuthUser actor,
            @Valid @RequestBody AdminDtos.CreateSessionRequest req,
            HttpServletRequest httpRequest) {
        TicketSessionEntity s = new TicketSessionEntity();
        s.setSpotId(req.spotId());
        s.setTicketTypeId(req.ticketTypeId());
        s.setVisitDate(req.visitDate());
        s.setSlotCode(req.slotCode());
        s.setStartTime(req.startTime());
        s.setEndTime(req.endTime());
        s.setBasePriceCents(req.basePriceCents());
        s.setCurrentPriceCents(req.basePriceCents());
        s.setTotalStock(req.totalStock());
        s.setAvailableStock(req.totalStock());
        s.setReservedStock(0);
        s.setSoldStock(0);
        s.setSaleStatus("ON_SALE");
        s = sessionRepository.saveAndFlush(s);

        redisStockService.forceSetStock(s.getId(), s.getAvailableStock());
        catalogService.invalidateCatalogCaches();
        auditService.record(actor, "ADMIN_CREATE_SESSION", "TICKET_SESSION", String.valueOf(s.getId()),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest),
                Map.of("spotId", req.spotId(), "totalStock", req.totalStock()));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(catalogService.toSessionView(s, s.getAvailableStock())));
    }

    @PostMapping("/sessions/{sessionId}/adjust-stock")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<CatalogDtos.SessionView> adjustStock(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable Long sessionId,
            @Valid @RequestBody AdminDtos.AdjustStockRequest req,
            HttpServletRequest httpRequest) {
        int updated = sessionRepository.adjustStock(sessionId, req.delta());
        if (updated != 1) {
            throw new BusinessException(ErrorCode.CONFLICT, "Invalid stock adjustment (would make stock negative or session missing)");
        }
        TicketSessionEntity session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Session not found"));

        StockLedgerEntity ledger = new StockLedgerEntity();
        ledger.setSessionId(sessionId);
        ledger.setReservationToken(idGenerator.nextPrefixed("ADJ"));
        ledger.setChangeType("ADMIN_ADJUST");
        ledger.setDeltaAvailable(req.delta());
        ledger.setDeltaReserved(0);
        ledger.setDeltaSold(0);
        ledger.setAfterAvailable(session.getAvailableStock());
        ledger.setAfterReserved(session.getReservedStock());
        ledger.setAfterSold(session.getSoldStock());
        stockLedgerRepository.save(ledger);

        int inFlight = redisStockService.countInFlightQuantity(sessionId);
        redisStockService.forceSetStock(sessionId, Math.max(0, session.getAvailableStock() - inFlight));
        catalogService.invalidateCatalogCaches();

        auditService.record(actor, "ADMIN_ADJUST_STOCK", "TICKET_SESSION", String.valueOf(sessionId),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest),
                Map.of("delta", req.delta(), "afterAvailable", session.getAvailableStock(), "reason", String.valueOf(req.reason())));
        return ApiResponse.ok(catalogService.toSessionView(session, session.getAvailableStock()));
    }

    @PatchMapping("/sessions/{sessionId}/status")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<CatalogDtos.SessionView> updateSessionStatus(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable Long sessionId,
            @Valid @RequestBody AdminDtos.UpdateSessionStatusRequest req,
            HttpServletRequest httpRequest) {
        TicketSessionEntity session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Session not found"));
        session.setSaleStatus(req.saleStatus());
        session.setUpdatedAt(Instant.now());
        session = sessionRepository.saveAndFlush(session);

        if ("ON_SALE".equals(req.saleStatus())) {
            redisStockService.forceWarmFromDbInternal(sessionId);
        } else {
            redisStockService.forceSetStock(sessionId, 0);
        }
        catalogService.invalidateCatalogCaches();

        auditService.record(actor, "ADMIN_UPDATE_SESSION_STATUS", "TICKET_SESSION", String.valueOf(sessionId),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest), Map.of("saleStatus", req.saleStatus()));
        return ApiResponse.ok(catalogService.toSessionView(session, session.getAvailableStock()));
    }

    @PostMapping("/pricing-rules")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ResponseEntity<ApiResponse<PricingRuleEntity>> createPricingRule(
            @AuthenticationPrincipal AuthUser actor,
            @Valid @RequestBody AdminDtos.CreatePricingRuleRequest req,
            HttpServletRequest httpRequest) {
        PricingRuleEntity rule = new PricingRuleEntity();
        rule.setSpotId(req.spotId());
        rule.setTicketTypeId(req.ticketTypeId());
        rule.setRuleName(req.ruleName());
        rule.setRuleType(req.ruleType());
        rule.setMinOccupancyPct(req.minOccupancyPct());
        rule.setMultiplierBps(req.multiplierBps() != null ? req.multiplierBps() : 10000);
        rule.setFixedPriceCents(req.fixedPriceCents());
        rule.setPriority(req.priority());
        rule.setEffectiveFrom(req.effectiveFrom());
        rule.setEffectiveTo(req.effectiveTo());
        rule.setActive(true);
        rule = pricingRuleRepository.saveAndFlush(rule);

        int recalculated = dynamicPricingService.recalculateAllActiveSessions();
        catalogService.invalidateCatalogCaches();
        auditService.record(actor, "ADMIN_CREATE_PRICING_RULE", "PRICING_RULE", String.valueOf(rule.getId()),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest),
                Map.of("ruleName", req.ruleName(), "sessionsRecalculated", recalculated));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(rule));
    }

    @PostMapping("/pricing-rules/recalculate")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Map<String, Object>> recalculatePrices(
            @AuthenticationPrincipal AuthUser actor,
            HttpServletRequest httpRequest) {
        int updated = dynamicPricingService.recalculateAllActiveSessions();
        catalogService.invalidateCatalogCaches();
        auditService.record(actor, "ADMIN_RECALCULATE_PRICES", "PRICING_RULE", "ALL",
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest), Map.of("updatedSessions", updated));
        return ApiResponse.ok(Map.of("updatedSessions", updated));
    }

    @PostMapping("/reconciliation/run")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<ReconciliationService.ReconciliationReport> triggerReconciliation(
            @AuthenticationPrincipal AuthUser actor,
            @RequestParam(defaultValue = "true") boolean autoRepair,
            HttpServletRequest httpRequest) {
        var report = reconciliationService.runReconciliation("MANUAL", autoRepair);
        auditService.record(actor, "ADMIN_TRIGGER_RECONCILIATION", "RECONCILIATION", report.runNo(),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest),
                Map.of("issuesFound", report.issuesFound(), "issuesRepaired", report.issuesRepaired()));
        return ApiResponse.ok(report);
    }

    @GetMapping("/reconciliation/runs")
    public ApiResponse<PageResult<ReconciliationRunEntity>> listReconciliationRuns(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<ReconciliationRunEntity> res = reconRunRepository.findAllByOrderByStartedAtDesc(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        return ApiResponse.ok(new PageResult<>(res.getContent(), res.getNumber(), res.getSize(), res.getTotalElements(), res.getTotalPages()));
    }

    @GetMapping("/reconciliation/runs/{runNo}/issues")
    public ApiResponse<List<ReconciliationIssueEntity>> listRunIssues(@PathVariable String runNo) {
        return ApiResponse.ok(reconIssueRepository.findByRunNoOrderByIdAsc(runNo));
    }

    @PatchMapping("/users/{userId}")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> updateUserRole(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable Long userId,
            @Valid @RequestBody AdminDtos.UpdateUserRoleRequest req,
            HttpServletRequest httpRequest) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "User not found"));
        user.setRole(req.role());
        user.setStatus(req.status());
        user.setUpdatedAt(Instant.now());
        userRepository.save(user);
        auditService.record(actor, "ADMIN_UPDATE_USER", "USER", String.valueOf(userId),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest),
                Map.of("role", req.role(), "status", req.status()));
        return ApiResponse.ok(Map.of("userId", userId, "role", user.getRole(), "status", user.getStatus()));
    }

    @GetMapping("/audit-logs")
    public ApiResponse<PageResult<AuditLogEntity>> listAuditLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        Page<AuditLogEntity> res = auditLogRepository.findAllByOrderByCreatedAtDesc(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 200)));
        return ApiResponse.ok(new PageResult<>(res.getContent(), res.getNumber(), res.getSize(), res.getTotalElements(), res.getTotalPages()));
    }

    @GetMapping("/alerts")
    public ApiResponse<PageResult<AlertEventEntity>> listAlerts(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        Page<AlertEventEntity> res = alertEventRepository.findAllByOrderByCreatedAtDesc(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 200)));
        return ApiResponse.ok(new PageResult<>(res.getContent(), res.getNumber(), res.getSize(), res.getTotalElements(), res.getTotalPages()));
    }

    @PostMapping("/alerts/{alertId}/resolve")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<AlertEventEntity> resolveAlert(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable Long alertId,
            HttpServletRequest httpRequest) {
        AlertEventEntity resolved = alertService.resolveAlert(alertId);
        auditService.record(actor, "ADMIN_RESOLVE_ALERT", "ALERT", String.valueOf(alertId),
                "SUCCESS", RateLimitFilter.extractClientIp(httpRequest), Map.of());
        return ApiResponse.ok(resolved);
    }

    @GetMapping("/monitoring/summary")
    public ApiResponse<Map<String, Object>> monitoringSummary() {
        return ApiResponse.ok(systemMonitorJob.snapshot());
    }
}

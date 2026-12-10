package com.scenic.ticketing.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.audit.AuditService;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.api.PageResult;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.inventory.StockLedgerEntity;
import com.scenic.ticketing.inventory.StockLedgerRepository;
import com.scenic.ticketing.security.AuthUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Service
public class OrderLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(OrderLifecycleService.class);

    private final TicketOrderRepository orderRepository;
    private final TicketSessionRepository sessionRepository;
    private final StockLedgerRepository stockLedgerRepository;
    private final RedisStockService redisStockService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Counter cancelledCounter;
    private final Counter expiredCounter;

    public OrderLifecycleService(TicketOrderRepository orderRepository,
                                 TicketSessionRepository sessionRepository,
                                 StockLedgerRepository stockLedgerRepository,
                                 RedisStockService redisStockService,
                                 AuditService auditService,
                                 ObjectMapper objectMapper,
                                 MeterRegistry meterRegistry) {
        this.orderRepository = orderRepository;
        this.sessionRepository = sessionRepository;
        this.stockLedgerRepository = stockLedgerRepository;
        this.redisStockService = redisStockService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.cancelledCounter = Counter.builder("ticketing.orders.closed").tag("reason", "cancelled").register(meterRegistry);
        this.expiredCounter = Counter.builder("ticketing.orders.closed").tag("reason", "expired").register(meterRegistry);
    }

    public OrderDtos.OrderView getOrder(String orderNo, AuthUser authUser, String clientIp) {
        Optional<TicketOrderEntity> dbOpt = orderRepository.findByOrderNo(orderNo);
        if (dbOpt.isPresent()) {
            TicketOrderEntity order = dbOpt.get();
            enforceOwnership(order.getUserId(), authUser, "ORDER_READ", orderNo, clientIp);
            return toView(order);
        }

        // Check Redis in-flight status cache (still strictly enforces ownership!)
        String cachedJson = redisStockService.getCachedOrderStatus(orderNo);
        if (cachedJson != null) {
            try {
                OrderDtos.OrderView view = objectMapper.readValue(cachedJson, OrderDtos.OrderView.class);
                enforceOwnership(view.userId(), authUser, "ORDER_READ", orderNo, clientIp);
                return view;
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ignored) {
            }
        }
        throw new BusinessException(ErrorCode.NOT_FOUND, "Order not found: " + orderNo);
    }

    public PageResult<OrderDtos.OrderView> listMyOrders(AuthUser authUser, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 0);
        Page<TicketOrderEntity> result = orderRepository.findByUserIdOrderByCreatedAtDesc(
                authUser.userId(), PageRequest.of(safePage, safeSize));
        return new PageResult<>(
                result.getContent().stream().map(this::toView).toList(),
                result.getNumber(),
                result.getSize(),
                result.getTotalElements(),
                result.getTotalPages()
        );
    }

    @Transactional
    public OrderDtos.OrderView cancelOrder(String orderNo, AuthUser authUser, String clientIp) {
        TicketOrderEntity order = orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Order not found: " + orderNo));

        enforceOwnership(order.getUserId(), authUser, "ORDER_CANCEL", orderNo, clientIp);

        if (order.getStatus() == OrderStatus.CANCELLED) {
            return toView(order); // Idempotent
        }
        if (!order.getStatus().canTransitionTo(OrderStatus.CANCELLED)) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot cancel order in status " + order.getStatus());
        }

        releaseOrderInventory(order, OrderStatus.CANCELLED, "RELEASE_CANCEL");
        cancelledCounter.increment();
        auditService.record(authUser, "ORDER_CANCEL", "TICKET_ORDER", orderNo, "SUCCESS", clientIp,
                Map.of("sessionId", order.getSessionId(), "quantity", order.getQuantity()));
        return toView(order);
    }

    @Transactional
    public boolean expireOrderIfPending(String orderNo) {
        Optional<TicketOrderEntity> opt = orderRepository.findByOrderNoForUpdate(orderNo);
        if (opt.isEmpty()) {
            return false;
        }
        TicketOrderEntity order = opt.get();
        if (order.getStatus() != OrderStatus.PENDING_PAYMENT) {
            return false;
        }
        if (order.getExpireAt().isAfter(Instant.now())) {
            return false;
        }

        releaseOrderInventory(order, OrderStatus.EXPIRED, "RELEASE_EXPIRE");
        expiredCounter.increment();
        log.debug("Order {} expired and {} ticket(s) returned to session {}",
                orderNo, order.getQuantity(), order.getSessionId());
        return true;
    }

    private void releaseOrderInventory(TicketOrderEntity order, OrderStatus targetStatus, String ledgerType) {
        Instant now = Instant.now();
        order.setStatus(targetStatus);
        order.setCancelledAt(now);
        order.setUpdatedAt(now);
        orderRepository.saveAndFlush(order);

        if (!stockLedgerRepository.existsByReservationTokenAndChangeType(order.getReservationToken(), ledgerType)) {
            int updated = sessionRepository.releaseReserved(order.getSessionId(), order.getQuantity());
            if (updated != 1) {
                throw new IllegalStateException("Failed to release reserved stock for order " + order.getOrderNo());
            }
            TicketSessionEntity session = sessionRepository.findById(order.getSessionId())
                    .orElseThrow(() -> new IllegalStateException("Session not found: " + order.getSessionId()));

            StockLedgerEntity ledger = new StockLedgerEntity();
            ledger.setSessionId(order.getSessionId());
            ledger.setOrderNo(order.getOrderNo());
            ledger.setReservationToken(order.getReservationToken());
            ledger.setChangeType(ledgerType);
            ledger.setDeltaAvailable(order.getQuantity());
            ledger.setDeltaReserved(-order.getQuantity());
            ledger.setDeltaSold(0);
            ledger.setAfterAvailable(session.getAvailableStock());
            ledger.setAfterReserved(session.getReservedStock());
            ledger.setAfterSold(session.getSoldStock());
            ledger.setCreatedAt(now);
            stockLedgerRepository.save(ledger);

            int totalCap = session.getTotalStock();
            Long sessionId = order.getSessionId();
            int qty = order.getQuantity();
            String orderNo = order.getOrderNo();
            runAfterCommit(() -> {
                redisStockService.restoreStockCapped(sessionId, qty, totalCap);
                redisStockService.evictOrderStatus(orderNo);
            });
        }
    }

    public void enforceOwnership(Long ownerUserId, AuthUser actor, String action, String resourceId, String clientIp) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "Authentication required");
        }
        if (actor.isAdmin()) {
            return;
        }
        if (!actor.userId().equals(ownerUserId)) {
            auditService.record(actor, action + "_IDOR_BLOCKED", "TICKET_ORDER", resourceId,
                    "DENIED", clientIp, Map.of("ownerUserId", ownerUserId, "actorUserId", actor.userId()));
            throw new BusinessException(ErrorCode.FORBIDDEN, "You do not have permission to access this order");
        }
    }

    public static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    public OrderDtos.OrderView toView(TicketOrderEntity o) {
        return new OrderDtos.OrderView(
                o.getOrderNo(), o.getUserId(), o.getSpotId(), o.getTicketTypeId(), o.getSessionId(),
                o.getQuantity(), o.getUnitPriceCents(), o.getTotalAmountCents(),
                MoneyUtils.formatYuan(o.getTotalAmountCents()),
                o.getPaidAmountCents(), o.getRefundedAmountCents(), o.getStatus().name(),
                o.getVisitorName(), o.getVisitorIdMasked(), o.getFailureReason(),
                o.getExpireAt(), o.getPaidAt(), o.getCancelledAt(), o.getRefundedAt(), o.getCreatedAt()
        );
    }
}

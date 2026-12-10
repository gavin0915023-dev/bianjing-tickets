package com.scenic.ticketing.refund;

import com.scenic.ticketing.audit.AuditService;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.api.PageResult;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.common.id.SnowflakeIdGenerator;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.inventory.StockLedgerEntity;
import com.scenic.ticketing.inventory.StockLedgerRepository;
import com.scenic.ticketing.order.OrderLifecycleService;
import com.scenic.ticketing.order.OrderStatus;
import com.scenic.ticketing.order.TicketOrderEntity;
import com.scenic.ticketing.order.TicketOrderRepository;
import com.scenic.ticketing.payment.PaymentStatus;
import com.scenic.ticketing.payment.PaymentTransactionEntity;
import com.scenic.ticketing.payment.PaymentTransactionRepository;
import com.scenic.ticketing.security.AuthUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

@Service
public class RefundService {

    private final RefundRecordRepository refundRepository;
    private final TicketOrderRepository orderRepository;
    private final PaymentTransactionRepository paymentRepository;
    private final TicketSessionRepository sessionRepository;
    private final StockLedgerRepository stockLedgerRepository;
    private final OrderLifecycleService orderLifecycleService;
    private final RedisStockService redisStockService;
    private final SnowflakeIdGenerator idGenerator;
    private final AuditService auditService;
    private final Counter refundSuccessCounter;
    private final Counter refundIdempotentCounter;

    public RefundService(RefundRecordRepository refundRepository,
                         TicketOrderRepository orderRepository,
                         PaymentTransactionRepository paymentRepository,
                         TicketSessionRepository sessionRepository,
                         StockLedgerRepository stockLedgerRepository,
                         OrderLifecycleService orderLifecycleService,
                         RedisStockService redisStockService,
                         SnowflakeIdGenerator idGenerator,
                         AuditService auditService,
                         MeterRegistry meterRegistry) {
        this.refundRepository = refundRepository;
        this.orderRepository = orderRepository;
        this.paymentRepository = paymentRepository;
        this.sessionRepository = sessionRepository;
        this.stockLedgerRepository = stockLedgerRepository;
        this.orderLifecycleService = orderLifecycleService;
        this.redisStockService = redisStockService;
        this.idGenerator = idGenerator;
        this.auditService = auditService;
        this.refundSuccessCounter = Counter.builder("ticketing.refunds.completed").tag("outcome", "success").register(meterRegistry);
        this.refundIdempotentCounter = Counter.builder("ticketing.refunds.completed").tag("outcome", "idempotent").register(meterRegistry);
    }

    @Transactional
    public RefundDtos.RefundView refundOrder(String orderNo,
                                             AuthUser authUser,
                                             String idempotencyKey,
                                             RefundDtos.RefundRequest request,
                                             String clientIp) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Valid Idempotency-Key header is required");
        }

        // Lock order row FIRST to serialize against payment/cancel/concurrent refunds
        TicketOrderEntity order = orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Order not found: " + orderNo));

        orderLifecycleService.enforceOwnership(order.getUserId(), authUser, "ORDER_REFUND", orderNo, clientIp);

        // Idempotency: duplicate refund request returns the existing refund record without double-refunding
        Optional<RefundRecordEntity> existing = refundRepository.findByOrderNo(orderNo);
        if (existing.isPresent()) {
            refundIdempotentCounter.increment();
            return toView(existing.get(), true);
        }

        if (order.getStatus() != OrderStatus.PAID) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Only PAID orders can be refunded; current status=" + order.getStatus());
        }

        PaymentTransactionEntity payment = paymentRepository
                .findFirstByOrderNoAndStatusOrderByIdDesc(orderNo, PaymentStatus.SUCCESS)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "No settled SUCCESS payment found for order " + orderNo));

        Instant now = Instant.now();
        long refundAmountCents = order.getPaidAmountCents();
        if (refundAmountCents <= 0 || refundAmountCents > payment.getAmountCents()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Invalid refundable amount");
        }

        // Strict state transitions: PAID -> REFUND_PENDING -> REFUNDED
        order.setStatus(OrderStatus.REFUND_PENDING);
        order.setUpdatedAt(now);
        orderRepository.saveAndFlush(order);

        RefundRecordEntity refund = new RefundRecordEntity();
        refund.setRefundNo(idGenerator.nextPrefixed("RFD"));
        refund.setOrderNo(orderNo);
        refund.setPaymentNo(payment.getPaymentNo());
        refund.setUserId(order.getUserId());
        refund.setAmountCents(refundAmountCents);
        refund.setReason(request != null && request.reason() != null && !request.reason().isBlank()
                ? request.reason().trim() : "USER_REQUESTED");
        refund.setStatus(RefundStatus.SUCCESS);
        refund.setIdempotencyKey(idempotencyKey);
        refund.setProviderRefundNo(idGenerator.nextPrefixed("PRFD"));
        refund.setRefundedAt(now);
        refund.setCreatedAt(now);
        refund.setUpdatedAt(now);
        refund = refundRepository.saveAndFlush(refund);

        order.setStatus(OrderStatus.REFUNDED);
        order.setRefundedAmountCents(refundAmountCents);
        order.setRefundedAt(now);
        order.setUpdatedAt(now);
        orderRepository.saveAndFlush(order);

        if (!stockLedgerRepository.existsByReservationTokenAndChangeType(order.getReservationToken(), "RELEASE_REFUND")) {
            int updated = sessionRepository.releaseSold(order.getSessionId(), order.getQuantity());
            if (updated != 1) {
                throw new IllegalStateException("Failed to release sold stock on refund for order " + orderNo);
            }
            TicketSessionEntity session = sessionRepository.findById(order.getSessionId())
                    .orElseThrow(() -> new IllegalStateException("Session not found: " + order.getSessionId()));

            StockLedgerEntity ledger = new StockLedgerEntity();
            ledger.setSessionId(order.getSessionId());
            ledger.setOrderNo(orderNo);
            ledger.setReservationToken(order.getReservationToken());
            ledger.setChangeType("RELEASE_REFUND");
            ledger.setDeltaAvailable(order.getQuantity());
            ledger.setDeltaReserved(0);
            ledger.setDeltaSold(-order.getQuantity());
            ledger.setAfterAvailable(session.getAvailableStock());
            ledger.setAfterReserved(session.getReservedStock());
            ledger.setAfterSold(session.getSoldStock());
            ledger.setCreatedAt(now);
            stockLedgerRepository.save(ledger);

            Long sessionId = order.getSessionId();
            int qty = order.getQuantity();
            int totalCap = session.getTotalStock();
            OrderLifecycleService.runAfterCommit(() -> {
                redisStockService.restoreStockCapped(sessionId, qty, totalCap);
                redisStockService.evictOrderStatus(orderNo);
            });
        }

        refundSuccessCounter.increment();
        auditService.record(authUser, "ORDER_REFUND", "TICKET_ORDER", orderNo, "SUCCESS", clientIp,
                Map.of("refundNo", refund.getRefundNo(), "amountCents", refundAmountCents, "quantity", order.getQuantity()));
        return toView(refund, false);
    }

    public PageResult<RefundDtos.RefundView> listMyRefunds(AuthUser authUser, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        Page<RefundRecordEntity> result = refundRepository.findByUserIdOrderByCreatedAtDesc(
                authUser.userId(), PageRequest.of(Math.max(page, 0), safeSize));
        return new PageResult<>(
                result.getContent().stream().map(r -> toView(r, false)).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()
        );
    }

    public RefundDtos.RefundView toView(RefundRecordEntity r, boolean idempotentReplay) {
        return new RefundDtos.RefundView(
                r.getRefundNo(), r.getOrderNo(), r.getPaymentNo(), r.getUserId(),
                r.getAmountCents(), MoneyUtils.formatYuan(r.getAmountCents()),
                r.getReason(), r.getStatus().name(), r.getProviderRefundNo(),
                r.getRefundedAt(), r.getCreatedAt(), idempotentReplay
        );
    }
}

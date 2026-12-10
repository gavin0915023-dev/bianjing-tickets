package com.scenic.ticketing.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.scenic.ticketing.monitoring.AlertService;
import com.scenic.ticketing.order.OrderLifecycleService;
import com.scenic.ticketing.order.OrderStatus;
import com.scenic.ticketing.order.TicketOrderEntity;
import com.scenic.ticketing.order.TicketOrderRepository;
import com.scenic.ticketing.refund.RefundRecordEntity;
import com.scenic.ticketing.refund.RefundRecordRepository;
import com.scenic.ticketing.refund.RefundStatus;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.CryptoService;
import com.scenic.ticketing.security.ReplayProtectionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentTransactionRepository paymentRepository;
    private final TicketOrderRepository orderRepository;
    private final TicketSessionRepository sessionRepository;
    private final StockLedgerRepository stockLedgerRepository;
    private final RefundRecordRepository refundRecordRepository;
    private final OrderLifecycleService orderLifecycleService;
    private final RedisStockService redisStockService;
    private final CryptoService cryptoService;
    private final ReplayProtectionService replayProtectionService;
    private final SnowflakeIdGenerator idGenerator;
    private final AuditService auditService;
    private final AlertService alertService;
    private final ObjectMapper objectMapper;
    private final Validator validator;
    private final Counter paymentSuccessCounter;
    private final Counter paymentDuplicateCounter;
    private final Counter latePaymentCounter;

    public PaymentService(PaymentTransactionRepository paymentRepository,
                          TicketOrderRepository orderRepository,
                          TicketSessionRepository sessionRepository,
                          StockLedgerRepository stockLedgerRepository,
                          RefundRecordRepository refundRecordRepository,
                          OrderLifecycleService orderLifecycleService,
                          RedisStockService redisStockService,
                          CryptoService cryptoService,
                          ReplayProtectionService replayProtectionService,
                          SnowflakeIdGenerator idGenerator,
                          AuditService auditService,
                          AlertService alertService,
                          ObjectMapper objectMapper,
                          Validator validator,
                          MeterRegistry meterRegistry) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.sessionRepository = sessionRepository;
        this.stockLedgerRepository = stockLedgerRepository;
        this.refundRecordRepository = refundRecordRepository;
        this.orderLifecycleService = orderLifecycleService;
        this.redisStockService = redisStockService;
        this.cryptoService = cryptoService;
        this.replayProtectionService = replayProtectionService;
        this.idGenerator = idGenerator;
        this.auditService = auditService;
        this.alertService = alertService;
        this.objectMapper = objectMapper;
        this.validator = validator;
        this.paymentSuccessCounter = Counter.builder("ticketing.payments.completed").tag("outcome", "success").register(meterRegistry);
        this.paymentDuplicateCounter = Counter.builder("ticketing.payments.completed").tag("outcome", "idempotent_duplicate").register(meterRegistry);
        this.latePaymentCounter = Counter.builder("ticketing.payments.completed").tag("outcome", "late_refund").register(meterRegistry);
    }

    @Transactional
    public PaymentDtos.PaymentView initiatePayment(AuthUser authUser,
                                                   String idempotencyKey,
                                                   PaymentDtos.InitiatePaymentRequest request,
                                                   String clientIp) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Valid Idempotency-Key header is required");
        }

        TicketOrderEntity order = orderRepository.findByOrderNoForUpdate(request.orderNo())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Order not found: " + request.orderNo()));

        orderLifecycleService.enforceOwnership(order.getUserId(), authUser, "PAYMENT_INIT", order.getOrderNo(), clientIp);

        Optional<PaymentTransactionEntity> existing = paymentRepository.findByOrderNoAndIdempotencyKey(order.getOrderNo(), idempotencyKey);
        if (existing.isPresent()) {
            return toView(existing.get());
        }

        if (order.getStatus() != OrderStatus.PENDING_PAYMENT) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Order is not payable in status " + order.getStatus());
        }
        if (order.getExpireAt().isBefore(Instant.now())) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION, "Order has already expired");
        }

        Instant now = Instant.now();
        PaymentTransactionEntity payment = new PaymentTransactionEntity();
        payment.setPaymentNo(idGenerator.nextPrefixed("PAY"));
        payment.setOrderNo(order.getOrderNo());
        payment.setUserId(order.getUserId());
        payment.setChannel(request.channel());
        payment.setAmountCents(order.getTotalAmountCents());
        payment.setStatus(PaymentStatus.INITIATED);
        payment.setIdempotencyKey(idempotencyKey);
        payment.setCreatedAt(now);
        payment.setUpdatedAt(now);

        try {
            payment = paymentRepository.saveAndFlush(payment);
        } catch (DataIntegrityViolationException dup) {
            payment = paymentRepository.findByOrderNoAndIdempotencyKey(order.getOrderNo(), idempotencyKey)
                    .orElseThrow(() -> dup);
        }

        return toView(payment);
    }

    /**
     * Verifies HMAC-SHA256 webhook authenticity + anti-replay nonce/timestamp, then atomically settles payment
     * against row-locked order. Never double-credits and never resurrects CANCELLED/EXPIRED/REFUNDED orders.
     */
    @Transactional
    public PaymentDtos.CallbackAck processAsyncCallback(String rawBody,
                                                        String timestamp,
                                                        String nonce,
                                                        String signature,
                                                        String clientIp) {
        // 1. Constant-time HMAC-SHA256 authenticity verification
        if (!cryptoService.verifyPaymentCallbackSignature(timestamp, nonce, rawBody, signature)) {
            auditService.record(null, "PAYMENT_CALLBACK_INVALID_SIGNATURE", "PAYMENT", "UNKNOWN",
                    "DENIED", clientIp, Map.of("timestamp", String.valueOf(timestamp), "nonce", String.valueOf(nonce)));
            alertService.raiseAlert("PAYMENT_WEBHOOK_SIGNATURE_INVALID", "HIGH",
                    "Rejected payment callback with invalid HMAC signature",
                    Map.of("clientIp", String.valueOf(clientIp), "nonce", String.valueOf(nonce)));
            throw new BusinessException(ErrorCode.INVALID_SIGNATURE, "Invalid payment callback signature");
        }

        // 2. Anti-replay timestamp + nonce check
        replayProtectionService.validateAndConsumeNonce("pay_cb", timestamp, nonce);

        // 3. Parse & validate payload
        PaymentDtos.PaymentCallbackRequest payload;
        try {
            payload = objectMapper.readValue(rawBody, PaymentDtos.PaymentCallbackRequest.class);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Malformed payment callback JSON");
        }
        Set<ConstraintViolation<PaymentDtos.PaymentCallbackRequest>> violations = validator.validate(payload);
        if (!violations.isEmpty()) {
            String msg = violations.stream().map(ConstraintViolation::getMessage).collect(Collectors.joining("; "));
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, msg);
        }

        // 4. Lock order FIRST (consistent lock order: ticket_orders -> ticket_sessions -> payments)
        TicketOrderEntity order = orderRepository.findByOrderNoForUpdate(payload.orderNo())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Order not found: " + payload.orderNo()));

        // 5. Idempotency check by unique provider_trade_no
        Optional<PaymentTransactionEntity> existingByTradeNo = paymentRepository.findByProviderTradeNo(payload.providerTradeNo());
        if (existingByTradeNo.isPresent()) {
            PaymentTransactionEntity existing = existingByTradeNo.get();
            paymentDuplicateCounter.increment();
            return new PaymentDtos.CallbackAck(
                    existing.getPaymentNo(),
                    order.getOrderNo(),
                    existing.getStatus().name(),
                    order.getStatus().name(),
                    true,
                    existing.getStatus() == PaymentStatus.LATE_REFUND_REQUIRED
            );
        }

        PaymentTransactionEntity payment = paymentRepository.findByPaymentNo(payload.paymentNo())
                .orElseGet(() -> {
                    // Out-of-order callback arriving even for externally initiated mock payment
                    PaymentTransactionEntity p = new PaymentTransactionEntity();
                    p.setPaymentNo(payload.paymentNo());
                    p.setOrderNo(order.getOrderNo());
                    p.setUserId(order.getUserId());
                    p.setChannel("MOCK_ALIPAY");
                    p.setAmountCents(payload.amountCents());
                    p.setStatus(PaymentStatus.INITIATED);
                    p.setIdempotencyKey("cb:" + payload.providerTradeNo());
                    p.setCreatedAt(Instant.now());
                    return p;
                });

        if (!payment.getOrderNo().equals(order.getOrderNo())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Payment does not match orderNo");
        }

        Instant now = Instant.now();
        payment.setCallbackPayload(rawBody);
        payment.setCallbackSignature(signature);
        payment.setUpdatedAt(now);

        if ("FAILED".equals(payload.result())) {
            if (payment.getStatus() == PaymentStatus.INITIATED) {
                payment.setStatus(PaymentStatus.FAILED);
                payment.setProviderTradeNo(payload.providerTradeNo());
                paymentRepository.save(payment);
            }
            return new PaymentDtos.CallbackAck(payment.getPaymentNo(), order.getOrderNo(),
                    payment.getStatus().name(), order.getStatus().name(), false, false);
        }

        // Amount integrity verification (exact integer cents)
        if (!payload.amountCents().equals(order.getTotalAmountCents())) {
            alertService.raiseAlert("PAYMENT_AMOUNT_MISMATCH", "CRITICAL",
                    "Callback payment amount does not match order total",
                    Map.of("orderNo", order.getOrderNo(), "expectedCents", order.getTotalAmountCents(),
                            "receivedCents", payload.amountCents(), "providerTradeNo", payload.providerTradeNo()));
            throw new BusinessException(ErrorCode.CONFLICT, "Payment amount mismatch");
        }

        // 6. Strict Finite State Machine Handling
        if (order.getStatus() == OrderStatus.PENDING_PAYMENT) {
            payment.setProviderTradeNo(payload.providerTradeNo());
            payment.setStatus(PaymentStatus.SUCCESS);
            payment.setPaidAt(now);
            paymentRepository.saveAndFlush(payment);

            order.setStatus(OrderStatus.PAID);
            order.setPaidAmountCents(payload.amountCents());
            order.setPaidAt(now);
            order.setUpdatedAt(now);
            orderRepository.saveAndFlush(order);

            if (!stockLedgerRepository.existsByReservationTokenAndChangeType(order.getReservationToken(), "CONFIRM_SOLD")) {
                int updated = sessionRepository.confirmSold(order.getSessionId(), order.getQuantity());
                if (updated != 1) {
                    throw new IllegalStateException("Failed to confirm reserved stock to sold for order " + order.getOrderNo());
                }
                TicketSessionEntity session = sessionRepository.findById(order.getSessionId())
                        .orElseThrow(() -> new IllegalStateException("Session not found: " + order.getSessionId()));

                StockLedgerEntity ledger = new StockLedgerEntity();
                ledger.setSessionId(order.getSessionId());
                ledger.setOrderNo(order.getOrderNo());
                ledger.setReservationToken(order.getReservationToken());
                ledger.setChangeType("CONFIRM_SOLD");
                ledger.setDeltaAvailable(0);
                ledger.setDeltaReserved(-order.getQuantity());
                ledger.setDeltaSold(order.getQuantity());
                ledger.setAfterAvailable(session.getAvailableStock());
                ledger.setAfterReserved(session.getReservedStock());
                ledger.setAfterSold(session.getSoldStock());
                ledger.setCreatedAt(now);
                stockLedgerRepository.save(ledger);
            }

            String ordNo = order.getOrderNo();
            OrderLifecycleService.runAfterCommit(() -> redisStockService.evictOrderStatus(ordNo));
            paymentSuccessCounter.increment();

            return new PaymentDtos.CallbackAck(payment.getPaymentNo(), order.getOrderNo(),
                    PaymentStatus.SUCCESS.name(), OrderStatus.PAID.name(), false, false);
        }

        // Late / Out-of-order / Duplicate-charge callback on CANCELLED, EXPIRED, PAID, REFUNDED, FAILED order:
        // NEVER resurrect a closed order or double-credit a paid order! Record as LATE_REFUND_REQUIRED.
        PaymentTransactionEntity anomalyPayment = payment;
        if (payment.getStatus() == PaymentStatus.SUCCESS && !payload.providerTradeNo().equals(payment.getProviderTradeNo())) {
            // A distinct providerTradeNo arrived against the same paymentNo -> record a separate ledger row
            anomalyPayment = new PaymentTransactionEntity();
            anomalyPayment.setPaymentNo(idGenerator.nextPrefixed("PAYL"));
            anomalyPayment.setOrderNo(order.getOrderNo());
            anomalyPayment.setUserId(order.getUserId());
            anomalyPayment.setChannel(payment.getChannel());
            anomalyPayment.setAmountCents(payload.amountCents());
            anomalyPayment.setIdempotencyKey("late:" + payload.providerTradeNo());
            anomalyPayment.setCreatedAt(now);
        }
        anomalyPayment.setProviderTradeNo(payload.providerTradeNo());
        anomalyPayment.setStatus(PaymentStatus.LATE_REFUND_REQUIRED);
        anomalyPayment.setCallbackPayload(rawBody);
        anomalyPayment.setCallbackSignature(signature);
        anomalyPayment.setPaidAt(now);
        anomalyPayment.setUpdatedAt(now);
        paymentRepository.saveAndFlush(anomalyPayment);

        // If order was CANCELLED or EXPIRED (never had a regular refund), record automatic late-payment refund compensation
        if ((order.getStatus() == OrderStatus.CANCELLED || order.getStatus() == OrderStatus.EXPIRED)
                && refundRecordRepository.findByOrderNo(order.getOrderNo()).isEmpty()) {
            RefundRecordEntity compRefund = new RefundRecordEntity();
            compRefund.setRefundNo(idGenerator.nextPrefixed("RFD"));
            compRefund.setOrderNo(order.getOrderNo());
            compRefund.setPaymentNo(anomalyPayment.getPaymentNo());
            compRefund.setUserId(order.getUserId());
            compRefund.setAmountCents(payload.amountCents());
            compRefund.setReason("AUTO_COMPENSATION_LATE_PAYMENT_ON_" + order.getStatus().name());
            compRefund.setStatus(RefundStatus.SUCCESS);
            compRefund.setIdempotencyKey("auto-late:" + payload.providerTradeNo());
            compRefund.setProviderRefundNo(idGenerator.nextPrefixed("PRFD"));
            compRefund.setRefundedAt(now);
            compRefund.setCreatedAt(now);
            compRefund.setUpdatedAt(now);
            refundRecordRepository.save(compRefund);
        }

        latePaymentCounter.increment();
        alertService.raiseAlert("LATE_OR_DUPLICATE_PAYMENT_CALLBACK", "HIGH",
                "Payment callback arrived for non-payable order; marked LATE_REFUND_REQUIRED",
                Map.of("orderNo", order.getOrderNo(), "orderStatus", order.getStatus().name(),
                        "providerTradeNo", payload.providerTradeNo(), "amountCents", payload.amountCents()));
        auditService.record(null, "PAYMENT_LATE_CALLBACK_COMPENSATED", "PAYMENT", anomalyPayment.getPaymentNo(),
                "COMPENSATED", clientIp, Map.of("orderNo", order.getOrderNo(), "orderStatus", order.getStatus().name()));

        return new PaymentDtos.CallbackAck(anomalyPayment.getPaymentNo(), order.getOrderNo(),
                PaymentStatus.LATE_REFUND_REQUIRED.name(), order.getStatus().name(), false, true);
    }

    public PageResult<PaymentDtos.PaymentView> listMyPayments(AuthUser authUser, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        Page<PaymentTransactionEntity> result = paymentRepository.findByUserIdOrderByCreatedAtDesc(
                authUser.userId(), PageRequest.of(Math.max(page, 0), safeSize));
        return new PageResult<>(
                result.getContent().stream().map(this::toView).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()
        );
    }

    public PaymentDtos.PaymentView getPayment(String paymentNo, AuthUser authUser, String clientIp) {
        PaymentTransactionEntity payment = paymentRepository.findByPaymentNo(paymentNo)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Payment not found: " + paymentNo));
        orderLifecycleService.enforceOwnership(payment.getUserId(), authUser, "PAYMENT_READ", paymentNo, clientIp);
        return toView(payment);
    }

    public PaymentDtos.PaymentView toView(PaymentTransactionEntity p) {
        return new PaymentDtos.PaymentView(
                p.getPaymentNo(), p.getOrderNo(), p.getUserId(), p.getChannel(),
                p.getProviderTradeNo(), p.getAmountCents(), MoneyUtils.formatYuan(p.getAmountCents()),
                p.getStatus().name(), p.getPaidAt(), p.getCreatedAt()
        );
    }
}

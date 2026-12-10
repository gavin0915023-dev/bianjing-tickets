package com.scenic.ticketing.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.catalog.CatalogService;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketTypeEntity;
import com.scenic.ticketing.common.api.ErrorCode;
import com.scenic.ticketing.common.exception.BusinessException;
import com.scenic.ticketing.common.id.SnowflakeIdGenerator;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.config.AppProperties;
import com.scenic.ticketing.config.RabbitConfig;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.CryptoService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Stage 1 high-concurrency admission service:
 * 1. Atomic Redis Lua pre-deduction + idempotency check + pending orphan marker.
 * 2. Persistent RabbitMQ publish with publisher confirms.
 * 3. Immediate Redis rollback if MQ publish fails or broker NACKs (zero leaked stock).
 */
@Service
public class OrderRushService {

    private static final Logger log = LoggerFactory.getLogger(OrderRushService.class);

    private final CatalogService catalogService;
    private final RedisStockService redisStockService;
    private final RabbitTemplate rabbitTemplate;
    private final SnowflakeIdGenerator idGenerator;
    private final CryptoService cryptoService;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final Counter acceptedCounter;
    private final Counter soldOutCounter;
    private final Counter idempotentHitCounter;
    private final Counter mqFailureCounter;

    public OrderRushService(CatalogService catalogService,
                            RedisStockService redisStockService,
                            RabbitTemplate rabbitTemplate,
                            SnowflakeIdGenerator idGenerator,
                            CryptoService cryptoService,
                            ObjectMapper objectMapper,
                            AppProperties appProperties,
                            MeterRegistry meterRegistry) {
        this.catalogService = catalogService;
        this.redisStockService = redisStockService;
        this.rabbitTemplate = rabbitTemplate;
        this.idGenerator = idGenerator;
        this.cryptoService = cryptoService;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
        this.acceptedCounter = Counter.builder("ticketing.rush.accepted").register(meterRegistry);
        this.soldOutCounter = Counter.builder("ticketing.rush.rejected").tag("reason", "sold_out").register(meterRegistry);
        this.idempotentHitCounter = Counter.builder("ticketing.rush.idempotent").register(meterRegistry);
        this.mqFailureCounter = Counter.builder("ticketing.rush.rejected").tag("reason", "mq_unavailable").register(meterRegistry);
    }

    public OrderDtos.RushAcceptedResponse acceptRushOrder(AuthUser authUser,
                                                          String idempotencyKey,
                                                          OrderDtos.RushOrderRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Valid Idempotency-Key header (1-64 chars) is required");
        }

        TicketSessionEntity session = catalogService.getSessionMetadataCached(request.sessionId());
        if (!"ON_SALE".equals(session.getSaleStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Ticket session is not open for sale");
        }
        if (session.getVisitDate() != null && session.getVisitDate().isBefore(LocalDate.now())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Cannot book ticket session for a past visit date");
        }
        TicketTypeEntity ticketType = catalogService.getTicketTypeCached(session.getTicketTypeId());
        if (request.quantity() > ticketType.getMaxPerOrder()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "Quantity exceeds max_per_order limit (" + ticketType.getMaxPerOrder() + ") for this ticket type");
        }

        String orderNo = idGenerator.nextPrefixed("ORD");
        String reservationToken = idGenerator.nextPrefixed("RSV");
        long unitPriceCents = session.getCurrentPriceCents();
        long totalAmountCents = MoneyUtils.multiplyExact(unitPriceCents, request.quantity());
        long expireSeconds = request.customExpireSeconds() != null
                ? request.customExpireSeconds()
                : appProperties.getOrder().getExpireSeconds();

        String idemPayload;
        String pendingPayload;
        try {
            idemPayload = objectMapper.writeValueAsString(Map.of(
                    "orderNo", orderNo,
                    "reservationToken", reservationToken,
                    "sessionId", session.getId(),
                    "quantity", request.quantity(),
                    "unitPriceCents", unitPriceCents,
                    "totalAmountCents", totalAmountCents
            ));
            pendingPayload = objectMapper.writeValueAsString(Map.of(
                    "orderNo", orderNo,
                    "userId", authUser.userId(),
                    "sessionId", session.getId(),
                    "quantity", request.quantity(),
                    "idempotencyKey", idempotencyKey
            ));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize reservation payload", ex);
        }

        RedisStockService.ReserveResult reserveResult = redisStockService.tryRushReserve(
                session.getId(),
                authUser.userId(),
                idempotencyKey,
                reservationToken,
                request.quantity(),
                idemPayload,
                pendingPayload
        );

        if (reserveResult.isIdempotentHit()) {
            idempotentHitCounter.increment();
            return parseIdempotentResponse(reserveResult.payload());
        }

        if (reserveResult.isSoldOut()) {
            soldOutCounter.increment();
            throw new BusinessException(ErrorCode.SOLD_OUT, "Insufficient ticket inventory for session " + session.getId());
        }

        if (!reserveResult.isReserved()) {
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Unable to reserve inventory");
        }

        String visitorIdEnc = cryptoService.encryptPii(request.visitorIdNo());
        String visitorIdMasked = request.visitorIdNo() != null ? cryptoService.maskIdCard(request.visitorIdNo()) : null;

        OrderDtos.OrderCreateMessage msg = new OrderDtos.OrderCreateMessage(
                orderNo,
                reservationToken,
                authUser.userId(),
                session.getSpotId(),
                session.getTicketTypeId(),
                session.getId(),
                request.quantity(),
                unitPriceCents,
                idempotencyKey,
                request.visitorName().trim(),
                visitorIdEnc,
                visitorIdMasked,
                expireSeconds,
                Instant.now()
        );

        // Cache pre-persisted status with userId so polling enforces strict ownership even before MySQL insert finishes
        cacheAcceptedStatus(orderNo, authUser.userId(), session, request.quantity(), unitPriceCents, totalAmountCents,
                request.visitorName().trim(), visitorIdMasked);

        try {
            CorrelationData correlation = new CorrelationData(reservationToken);
            rabbitTemplate.convertAndSend(
                    RabbitConfig.ORDER_EXCHANGE,
                    RabbitConfig.ORDER_CREATE_RK,
                    msg,
                    message -> {
                        message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                        message.getMessageProperties().setMessageId(reservationToken);
                        return message;
                    },
                    correlation
            );
            CorrelationData.Confirm confirm = correlation.getFuture()
                    .get(appProperties.getOrder().getRushConfirmTimeoutMs(), TimeUnit.MILLISECONDS);
            if (confirm == null || !confirm.isAck()) {
                throw new IllegalStateException("RabbitMQ publisher confirm NACK: " + (confirm != null ? confirm.getReason() : "null"));
            }
        } catch (Exception ex) {
            mqFailureCounter.increment();
            log.error("MQ publish failed for orderNo={}, rolling back Redis stock: {}", orderNo, ex.getMessage());
            redisStockService.rollbackReservation(
                    session.getId(), authUser.userId(), idempotencyKey,
                    reservationToken, request.quantity(), session.getTotalStock());
            redisStockService.evictOrderStatus(orderNo);
            throw new BusinessException(ErrorCode.DEPENDENCY_UNAVAILABLE,
                    "Order queue temporarily unavailable; reservation rolled back safely");
        }

        acceptedCounter.increment();
        return new OrderDtos.RushAcceptedResponse(
                orderNo,
                reservationToken,
                OrderStatus.ACCEPTED.name(),
                session.getId(),
                request.quantity(),
                unitPriceCents,
                totalAmountCents,
                MoneyUtils.formatYuan(totalAmountCents),
                "/api/v1/orders/" + orderNo,
                false
        );
    }

    private void cacheAcceptedStatus(String orderNo, Long userId, TicketSessionEntity session,
                                     int qty, long unitPriceCents, long totalAmountCents,
                                     String visitorName, String visitorIdMasked) {
        try {
            OrderDtos.OrderView view = new OrderDtos.OrderView(
                    orderNo, userId, session.getSpotId(), session.getTicketTypeId(), session.getId(),
                    qty, unitPriceCents, totalAmountCents, MoneyUtils.formatYuan(totalAmountCents),
                    0L, 0L, OrderStatus.ACCEPTED.name(), visitorName, visitorIdMasked, null,
                    null, null, null, null, Instant.now()
            );
            redisStockService.cacheOrderStatus(orderNo, objectMapper.writeValueAsString(view));
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private OrderDtos.RushAcceptedResponse parseIdempotentResponse(String json) {
        try {
            Map<String, Object> m = objectMapper.readValue(json, Map.class);
            String orderNo = String.valueOf(m.get("orderNo"));
            String token = String.valueOf(m.get("reservationToken"));
            Long sessionId = Long.parseLong(String.valueOf(m.get("sessionId")));
            Integer qty = Integer.parseInt(String.valueOf(m.get("quantity")));
            Long unitPrice = Long.parseLong(String.valueOf(m.get("unitPriceCents")));
            Long total = Long.parseLong(String.valueOf(m.get("totalAmountCents")));
            return new OrderDtos.RushAcceptedResponse(
                    orderNo, token, OrderStatus.ACCEPTED.name(), sessionId, qty,
                    unitPrice, total, MoneyUtils.formatYuan(total), "/api/v1/orders/" + orderNo, true
            );
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "Duplicate request already accepted");
        }
    }
}

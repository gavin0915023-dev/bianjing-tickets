package com.scenic.ticketing.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.config.RabbitConfig;
import com.scenic.ticketing.inventory.StockLedgerEntity;
import com.scenic.ticketing.inventory.StockLedgerRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Stage 2 authoritative MySQL ACID persistence for rush-accepted orders.
 * Enforces idempotency, atomic SQL stock reservation, append-only stock ledger,
 * and transactional outbox scheduling for order timeout close.
 */
@Service
public class OrderPersistenceService {

    private static final Logger log = LoggerFactory.getLogger(OrderPersistenceService.class);

    private final TicketOrderRepository orderRepository;
    private final TicketSessionRepository sessionRepository;
    private final StockLedgerRepository stockLedgerRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final Counter persistedCounter;
    private final Counter dbRejectedCounter;

    public OrderPersistenceService(TicketOrderRepository orderRepository,
                                   TicketSessionRepository sessionRepository,
                                   StockLedgerRepository stockLedgerRepository,
                                   OutboxEventRepository outboxEventRepository,
                                   ObjectMapper objectMapper,
                                   MeterRegistry meterRegistry) {
        this.orderRepository = orderRepository;
        this.sessionRepository = sessionRepository;
        this.stockLedgerRepository = stockLedgerRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
        this.persistedCounter = Counter.builder("ticketing.orders.persisted").tag("outcome", "pending_payment").register(meterRegistry);
        this.dbRejectedCounter = Counter.builder("ticketing.orders.persisted").tag("outcome", "db_sold_out").register(meterRegistry);
    }

    public record PersistOutcome(TicketOrderEntity order, boolean alreadyExisted, boolean stockExhausted, int dbAvailableStock, int totalStockCap) {}

    @Transactional
    public PersistOutcome persistOrder(OrderDtos.OrderCreateMessage msg) {
        // Idempotency guard against RabbitMQ redelivery or crash-after-commit
        Optional<TicketOrderEntity> existingByToken = orderRepository.findByReservationToken(msg.reservationToken());
        if (existingByToken.isPresent()) {
            return new PersistOutcome(existingByToken.get(), true, false, -1, Integer.MAX_VALUE);
        }
        Optional<TicketOrderEntity> existingByIdem = orderRepository.findByUserIdAndIdempotencyKey(msg.userId(), msg.idempotencyKey());
        if (existingByIdem.isPresent()) {
            int cap = sessionRepository.findById(msg.sessionId()).map(TicketSessionEntity::getTotalStock).orElse(Integer.MAX_VALUE);
            return new PersistOutcome(existingByIdem.get(), true, false, -1, cap);
        }

        int updated = sessionRepository.reserveStock(msg.sessionId(), msg.quantity());
        TicketSessionEntity session = sessionRepository.findById(msg.sessionId())
                .orElseThrow(() -> new IllegalStateException("Session disappeared: " + msg.sessionId()));

        long totalAmountCents = MoneyUtils.multiplyExact(msg.unitPriceCents(), msg.quantity());
        Instant now = Instant.now();
        Instant expireAt = now.plusSeconds(msg.expireSeconds());

        TicketOrderEntity order = new TicketOrderEntity();
        order.setOrderNo(msg.orderNo());
        order.setUserId(msg.userId());
        order.setSpotId(msg.spotId());
        order.setTicketTypeId(msg.ticketTypeId());
        order.setSessionId(msg.sessionId());
        order.setQuantity(msg.quantity());
        order.setUnitPriceCents(msg.unitPriceCents());
        order.setTotalAmountCents(totalAmountCents);
        order.setPaidAmountCents(0L);
        order.setRefundedAmountCents(0L);
        order.setIdempotencyKey(msg.idempotencyKey());
        order.setReservationToken(msg.reservationToken());
        order.setVisitorName(msg.visitorName());
        order.setVisitorIdEncrypted(msg.visitorIdEncrypted());
        order.setVisitorIdMasked(msg.visitorIdMasked());
        order.setExpireAt(expireAt);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        if (updated == 0) {
            // Defense-in-depth: even if Redis lost state or drifted, MySQL NEVER oversells.
            order.setStatus(OrderStatus.FAILED);
            order.setFailureReason("INSUFFICIENT_STOCK_AT_DB");
            order = saveIdempotently(order);
            dbRejectedCounter.increment();
            log.warn("Order {} rejected at DB layer due to insufficient stock on session {}", msg.orderNo(), msg.sessionId());
            return new PersistOutcome(order, false, true, session.getAvailableStock(), session.getTotalStock());
        }

        order.setStatus(OrderStatus.PENDING_PAYMENT);
        order = saveIdempotently(order);

        // Append-only stock ledger (UNIQUE on reservation_token + change_type)
        StockLedgerEntity ledger = new StockLedgerEntity();
        ledger.setSessionId(msg.sessionId());
        ledger.setOrderNo(order.getOrderNo());
        ledger.setReservationToken(msg.reservationToken());
        ledger.setChangeType("RESERVE");
        ledger.setDeltaAvailable(-msg.quantity());
        ledger.setDeltaReserved(msg.quantity());
        ledger.setDeltaSold(0);
        ledger.setAfterAvailable(session.getAvailableStock());
        ledger.setAfterReserved(session.getReservedStock());
        ledger.setAfterSold(session.getSoldStock());
        ledger.setCreatedAt(now);
        stockLedgerRepository.save(ledger);

        // Transactional Outbox for delayed order timeout message
        scheduleTimeoutOutbox(order.getOrderNo(), msg.expireSeconds() * 1000L, now);

        persistedCounter.increment();
        return new PersistOutcome(order, false, false, session.getAvailableStock(), session.getTotalStock());
    }

    private TicketOrderEntity saveIdempotently(TicketOrderEntity order) {
        try {
            return orderRepository.saveAndFlush(order);
        } catch (DataIntegrityViolationException dup) {
            return orderRepository.findByReservationToken(order.getReservationToken())
                    .or(() -> orderRepository.findByUserIdAndIdempotencyKey(order.getUserId(), order.getIdempotencyKey()))
                    .orElseThrow(() -> dup);
        }
    }

    private void scheduleTimeoutOutbox(String orderNo, long delayMs, Instant now) {
        try {
            OutboxEventEntity outbox = new OutboxEventEntity();
            outbox.setEventId("TIMEOUT:" + orderNo);
            outbox.setAggregateType("TICKET_ORDER");
            outbox.setAggregateId(orderNo);
            outbox.setExchangeName(RabbitConfig.ORDER_EXCHANGE);
            outbox.setRoutingKey(RabbitConfig.ORDER_TIMEOUT_DELAY_RK);
            outbox.setPayload(objectMapper.writeValueAsString(new OrderDtos.OrderTimeoutMessage(orderNo, now)));
            outbox.setDelayMs(Math.max(1000L, delayMs));
            outbox.setStatus("NEW");
            outbox.setRetryCount(0);
            outbox.setNextRetryAt(now);
            outbox.setUpdatedAt(now);
            outboxEventRepository.save(outbox);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to create timeout outbox event for " + orderNo, ex);
        }
    }
}

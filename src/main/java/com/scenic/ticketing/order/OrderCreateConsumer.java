package com.scenic.ticketing.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.config.RabbitConfig;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.monitoring.AlertService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import java.io.IOException;
import java.util.Map;

@Component
public class OrderCreateConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderCreateConsumer.class);

    private final OrderPersistenceService persistenceService;
    private final RedisStockService redisStockService;
    private final ObjectMapper objectMapper;
    private final AlertService alertService;

    public OrderCreateConsumer(OrderPersistenceService persistenceService,
                               RedisStockService redisStockService,
                               ObjectMapper objectMapper,
                               AlertService alertService) {
        this.persistenceService = persistenceService;
        this.redisStockService = redisStockService;
        this.objectMapper = objectMapper;
        this.alertService = alertService;
    }

    @RabbitListener(queues = RabbitConfig.ORDER_CREATE_QUEUE)
    public void onOrderCreate(OrderDtos.OrderCreateMessage msg, Message rawMessage, Channel channel) throws IOException {
        long deliveryTag = rawMessage.getMessageProperties().getDeliveryTag();
        try {
            OrderPersistenceService.PersistOutcome outcome = persistenceService.persistOrder(msg);
            TicketOrderEntity order = outcome.order();

            // Post-commit Redis synchronization (non-fatal if Redis momentarily down; reconciler heals)
            if (outcome.alreadyExisted() && !order.getReservationToken().equals(msg.reservationToken())) {
                // Redis idem key expired before retry; roll back duplicate Redis pre-deduction
                redisStockService.rollbackReservation(msg.sessionId(), null, null,
                        msg.reservationToken(), msg.quantity(), outcome.totalStockCap());
            } else {
                redisStockService.markReservationPersisted(msg.sessionId(), msg.reservationToken(), msg.quantity());
            }
            if (outcome.stockExhausted() && outcome.dbAvailableStock() >= 0) {
                redisStockService.forceSetStock(msg.sessionId(), outcome.dbAvailableStock());
            }
            cacheOrderView(order);

            channel.basicAck(deliveryTag, false);
        } catch (TransientDataAccessException | DataAccessResourceFailureException | CannotCreateTransactionException transientEx) {
            log.warn("Transient DB error persisting order {}: {} -> requeuing after backoff",
                    msg.orderNo(), transientEx.getMessage());
            try {
                Thread.sleep(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            channel.basicNack(deliveryTag, false, true);
        } catch (Exception fatalEx) {
            log.error("Fatal error processing order create message orderNo={}, routing to DLQ", msg.orderNo(), fatalEx);
            alertService.raiseAlert("ORDER_CONSUME_DLQ", "HIGH",
                    "Order create message routed to DLQ",
                    Map.of("orderNo", msg.orderNo(), "error", String.valueOf(fatalEx.getMessage())));
            channel.basicNack(deliveryTag, false, false);
        }
    }

    private void cacheOrderView(TicketOrderEntity o) {
        try {
            OrderDtos.OrderView view = new OrderDtos.OrderView(
                    o.getOrderNo(), o.getUserId(), o.getSpotId(), o.getTicketTypeId(), o.getSessionId(),
                    o.getQuantity(), o.getUnitPriceCents(), o.getTotalAmountCents(),
                    MoneyUtils.formatYuan(o.getTotalAmountCents()),
                    o.getPaidAmountCents(), o.getRefundedAmountCents(), o.getStatus().name(),
                    o.getVisitorName(), o.getVisitorIdMasked(), o.getFailureReason(),
                    o.getExpireAt(), o.getPaidAt(), o.getCancelledAt(), o.getRefundedAt(), o.getCreatedAt()
            );
            redisStockService.cacheOrderStatus(o.getOrderNo(), objectMapper.writeValueAsString(view));
        } catch (Exception ignored) {
        }
    }
}

package com.scenic.ticketing.order;

import com.rabbitmq.client.Channel;
import com.scenic.ticketing.config.RabbitConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

@Component
public class OrderTimeoutWorkers {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutWorkers.class);

    private final OrderLifecycleService orderLifecycleService;
    private final TicketOrderRepository orderRepository;

    public OrderTimeoutWorkers(OrderLifecycleService orderLifecycleService,
                               TicketOrderRepository orderRepository) {
        this.orderLifecycleService = orderLifecycleService;
        this.orderRepository = orderRepository;
    }

    @RabbitListener(queues = RabbitConfig.ORDER_TIMEOUT_EXECUTE_QUEUE)
    public void onOrderTimeout(OrderDtos.OrderTimeoutMessage msg, Message rawMessage, Channel channel) throws IOException {
        long deliveryTag = rawMessage.getMessageProperties().getDeliveryTag();
        try {
            if (msg != null && msg.orderNo() != null) {
                orderLifecycleService.expireOrderIfPending(msg.orderNo());
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception ex) {
            log.warn("Timeout close retry for order {}: {}", msg != null ? msg.orderNo() : "null", ex.getMessage());
            channel.basicNack(deliveryTag, false, true);
        }
    }

    /**
     * Database fallback sweep guarantees expired orders are closed even if RabbitMQ restarts
     * or loses delayed queue messages.
     */
    @Scheduled(fixedDelayString = "${app.scheduling.timeout-fallback-ms:5000}")
    public void fallbackSweepExpiredOrders() {
        List<String> expiredOrderNos;
        try {
            expiredOrderNos = orderRepository.findExpiredPendingOrderNos(Instant.now(), 200);
        } catch (Exception ex) {
            log.debug("Timeout fallback sweep skipped (DB unavailable): {}", ex.getMessage());
            return;
        }
        int closed = 0;
        for (String orderNo : expiredOrderNos) {
            try {
                if (orderLifecycleService.expireOrderIfPending(orderNo)) {
                    closed++;
                }
            } catch (Exception ex) {
                log.warn("Fallback expire failed for order {}: {}", orderNo, ex.getMessage());
            }
        }
        if (closed > 0) {
            log.info("Fallback timeout sweeper expired {} overdue pending orders", closed);
        }
    }
}

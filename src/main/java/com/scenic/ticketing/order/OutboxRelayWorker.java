package com.scenic.ticketing.order;

import com.scenic.ticketing.monitoring.AlertService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Multi-instance safe Transactional Outbox Relay using MySQL 8 FOR UPDATE SKIP LOCKED.
 */
@Component
public class OutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayWorker.class);
    private static final int MAX_RETRIES = 10;

    private final OutboxEventRepository outboxEventRepository;
    private final RabbitTemplate rabbitTemplate;
    private final AlertService alertService;

    public OutboxRelayWorker(OutboxEventRepository outboxEventRepository,
                             RabbitTemplate rabbitTemplate,
                             AlertService alertService) {
        this.outboxEventRepository = outboxEventRepository;
        this.rabbitTemplate = rabbitTemplate;
        this.alertService = alertService;
    }

    @Scheduled(fixedDelayString = "${app.scheduling.outbox-relay-ms:1000}")
    @Transactional
    public void relayPendingEvents() {
        List<OutboxEventEntity> batch;
        try {
            batch = outboxEventRepository.claimPendingBatch(Instant.now(), 100);
        } catch (Exception ex) {
            log.debug("Outbox claim skipped due to DB unavailability: {}", ex.getMessage());
            return;
        }
        if (batch.isEmpty()) {
            return;
        }

        for (OutboxEventEntity event : batch) {
            try {
                CorrelationData cd = new CorrelationData(event.getEventId());
                MessageProperties props = new MessageProperties();
                props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                props.setMessageId(event.getEventId());
                if (event.getDelayMs() != null && event.getDelayMs() > 0) {
                    props.setExpiration(String.valueOf(event.getDelayMs()));
                }
                org.springframework.amqp.core.Message amqpMsg =
                        new org.springframework.amqp.core.Message(event.getPayload().getBytes(StandardCharsets.UTF_8), props);
                rabbitTemplate.send(event.getExchangeName(), event.getRoutingKey(), amqpMsg, cd);

                CorrelationData.Confirm confirm = cd.getFuture().get(3, TimeUnit.SECONDS);
                if (confirm == null || !confirm.isAck()) {
                    throw new IllegalStateException("RabbitMQ NACK for outbox event " + event.getEventId());
                }
                event.setStatus("PUBLISHED");
                event.setUpdatedAt(Instant.now());
            } catch (Exception ex) {
                int retries = event.getRetryCount() + 1;
                event.setRetryCount(retries);
                event.setUpdatedAt(Instant.now());
                if (retries >= MAX_RETRIES) {
                    event.setStatus("DEAD");
                    alertService.raiseAlert("OUTBOX_DEAD_EVENT", "HIGH",
                            "Outbox event exceeded max retries",
                            Map.of("eventId", event.getEventId(), "aggregateId", event.getAggregateId(), "error", String.valueOf(ex.getMessage())));
                } else {
                    long backoffSec = Math.min(60, 1L << Math.min(retries, 6));
                    event.setNextRetryAt(Instant.now().plusSeconds(backoffSec));
                }
                log.warn("Outbox relay failed for {} (attempt {}): {}", event.getEventId(), retries, ex.getMessage());
            }
        }
        outboxEventRepository.saveAll(batch);
    }
}

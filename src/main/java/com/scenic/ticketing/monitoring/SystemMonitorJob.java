package com.scenic.ticketing.monitoring;

import com.scenic.ticketing.order.OutboxEventRepository;
import com.scenic.ticketing.order.TicketOrderRepository;
import com.scenic.ticketing.reconciliation.ReconciliationIssueRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class SystemMonitorJob {

    private static final Logger log = LoggerFactory.getLogger(SystemMonitorJob.class);

    private final OutboxEventRepository outboxEventRepository;
    private final AlertEventRepository alertEventRepository;
    private final ReconciliationIssueRepository reconciliationIssueRepository;
    private final TicketOrderRepository orderRepository;
    private final AlertService alertService;

    private final AtomicLong deadOutboxGauge = new AtomicLong(0);
    private final AtomicLong openAlertsGauge = new AtomicLong(0);
    private final AtomicLong unresolvedReconGauge = new AtomicLong(0);

    public SystemMonitorJob(OutboxEventRepository outboxEventRepository,
                            AlertEventRepository alertEventRepository,
                            ReconciliationIssueRepository reconciliationIssueRepository,
                            TicketOrderRepository orderRepository,
                            AlertService alertService,
                            MeterRegistry meterRegistry) {
        this.outboxEventRepository = outboxEventRepository;
        this.alertEventRepository = alertEventRepository;
        this.reconciliationIssueRepository = reconciliationIssueRepository;
        this.orderRepository = orderRepository;
        this.alertService = alertService;

        Gauge.builder("ticketing.outbox.dead.count", deadOutboxGauge, AtomicLong::get).register(meterRegistry);
        Gauge.builder("ticketing.alerts.open.count", openAlertsGauge, AtomicLong::get).register(meterRegistry);
        Gauge.builder("ticketing.reconciliation.unresolved.count", unresolvedReconGauge, AtomicLong::get).register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${app.scheduling.alert-check-ms:15000}")
    public void pollHealthMetrics() {
        try {
            long dead = outboxEventRepository.countByStatus("DEAD");
            long openAlerts = alertEventRepository.countByStatus("OPEN");
            long unresolvedRecon = reconciliationIssueRepository.countByRepairedFalse();
            deadOutboxGauge.set(dead);
            openAlertsGauge.set(openAlerts);
            unresolvedReconGauge.set(unresolvedRecon);

            if (dead > 0) {
                log.warn("Monitor detected {} DEAD outbox events", dead);
            }
        } catch (Exception ex) {
            log.debug("Monitor poll skipped during dependency outage: {}", ex.getMessage());
        }
    }

    public Map<String, Object> snapshot() {
        return Map.of(
                "deadOutboxEvents", outboxEventRepository.countByStatus("DEAD"),
                "pendingOutboxEvents", outboxEventRepository.countByStatus("NEW"),
                "openAlerts", alertEventRepository.countByStatus("OPEN"),
                "unresolvedReconciliationIssues", reconciliationIssueRepository.countByRepairedFalse(),
                "totalOrders", orderRepository.count()
        );
    }
}

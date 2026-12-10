package com.scenic.ticketing.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final AlertEventRepository repository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public AlertService(AlertEventRepository repository, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void raiseAlert(String alertCode, String severity, String title, Map<String, Object> detail) {
        Counter.builder("ticketing.alerts.raised")
                .tag("code", alertCode)
                .tag("severity", severity)
                .register(meterRegistry)
                .increment();
        log.warn("SYSTEM ALERT [{}][{}]: {} | detail={}", severity, alertCode, title, detail);
        try {
            AlertEventEntity alert = new AlertEventEntity();
            alert.setAlertCode(alertCode);
            alert.setSeverity(severity);
            alert.setTitle(title);
            alert.setDetailJson(detail != null ? objectMapper.writeValueAsString(detail) : null);
            alert.setStatus("OPEN");
            alert.setCreatedAt(Instant.now());
            repository.save(alert);
        } catch (Exception ex) {
            log.error("Failed to persist alert {}: {}", alertCode, ex.getMessage());
        }
    }

    @Transactional
    public AlertEventEntity resolveAlert(Long alertId) {
        AlertEventEntity entity = repository.findById(alertId)
                .orElseThrow(() -> new IllegalArgumentException("Alert not found: " + alertId));
        entity.setStatus("RESOLVED");
        entity.setResolvedAt(Instant.now());
        return repository.save(entity);
    }
}

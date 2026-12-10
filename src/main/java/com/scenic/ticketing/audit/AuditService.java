package com.scenic.ticketing.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.security.AuthUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    public AuditService(AuditLogRepository auditLogRepository, ObjectMapper objectMapper) {
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(AuthUser actor, String action, String resourceType, String resourceId,
                       String outcome, String clientIp, Map<String, Object> detail) {
        try {
            AuditLogEntity entity = new AuditLogEntity();
            if (actor != null) {
                entity.setActorUserId(actor.userId());
                entity.setActorUsername(actor.username());
                entity.setActorRole(actor.role());
            }
            entity.setAction(action);
            entity.setResourceType(resourceType);
            entity.setResourceId(resourceId);
            entity.setOutcome(outcome);
            entity.setClientIp(clientIp);
            entity.setRequestId(MDC.get("requestId"));
            entity.setDetailJson(detail != null ? objectMapper.writeValueAsString(detail) : null);
            entity.setCreatedAt(Instant.now());
            auditLogRepository.save(entity);
        } catch (Exception ex) {
            log.warn("Failed to persist audit log for action={}: {}", action, ex.getMessage());
        }
    }
}

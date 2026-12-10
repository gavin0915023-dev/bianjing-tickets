package com.scenic.ticketing.config;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String instanceId = "app-local";
    private long workerId = 1L;
    private Security security = new Security();
    private Order order = new Order();
    private RateLimit rateLimit = new RateLimit();
    private Scheduling scheduling = new Scheduling();

    @PostConstruct
    public void validate() {
        if (!security.strictSecretValidation) {
            return;
        }
        requireMinLength("JWT_SECRET (app.security.jwt-secret)", security.jwtSecret, 32);
        requireMinLength("PAYMENT_WEBHOOK_SECRET (app.security.payment-webhook-secret)", security.paymentWebhookSecret, 24);
        if (security.dataEncryptionKey == null || security.dataEncryptionKey.isBlank()) {
            throw new IllegalStateException("DATA_ENCRYPTION_KEY (app.security.data-encryption-key) must be provided via environment variable");
        }
        byte[] decoded = Base64.getDecoder().decode(security.dataEncryptionKey);
        if (decoded.length != 32) {
            throw new IllegalStateException("DATA_ENCRYPTION_KEY must be a Base64-encoded 32-byte (256-bit) AES key");
        }
    }

    private void requireMinLength(String name, String value, int minBytes) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length < minBytes) {
            throw new IllegalStateException(name + " must be set via environment variable with at least " + minBytes + " bytes");
        }
    }

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }
    public long getWorkerId() { return workerId; }
    public void setWorkerId(long workerId) { this.workerId = workerId; }
    public Security getSecurity() { return security; }
    public void setSecurity(Security security) { this.security = security; }
    public Order getOrder() { return order; }
    public void setOrder(Order order) { this.order = order; }
    public RateLimit getRateLimit() { return rateLimit; }
    public void setRateLimit(RateLimit rateLimit) { this.rateLimit = rateLimit; }
    public Scheduling getScheduling() { return scheduling; }
    public void setScheduling(Scheduling scheduling) { this.scheduling = scheduling; }

    public static class Security {
        private String jwtSecret;
        private long jwtExpirationSeconds = 7200;
        private String dataEncryptionKey;
        private String paymentWebhookSecret;
        private long replayWindowSeconds = 300;
        private String adminBootstrapUsername = "admin";
        private String adminBootstrapPassword;
        private boolean strictSecretValidation = true;

        public String getJwtSecret() { return jwtSecret; }
        public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
        public long getJwtExpirationSeconds() { return jwtExpirationSeconds; }
        public void setJwtExpirationSeconds(long jwtExpirationSeconds) { this.jwtExpirationSeconds = jwtExpirationSeconds; }
        public String getDataEncryptionKey() { return dataEncryptionKey; }
        public void setDataEncryptionKey(String dataEncryptionKey) { this.dataEncryptionKey = dataEncryptionKey; }
        public String getPaymentWebhookSecret() { return paymentWebhookSecret; }
        public void setPaymentWebhookSecret(String paymentWebhookSecret) { this.paymentWebhookSecret = paymentWebhookSecret; }
        public long getReplayWindowSeconds() { return replayWindowSeconds; }
        public void setReplayWindowSeconds(long replayWindowSeconds) { this.replayWindowSeconds = replayWindowSeconds; }
        public String getAdminBootstrapUsername() { return adminBootstrapUsername; }
        public void setAdminBootstrapUsername(String adminBootstrapUsername) { this.adminBootstrapUsername = adminBootstrapUsername; }
        public String getAdminBootstrapPassword() { return adminBootstrapPassword; }
        public void setAdminBootstrapPassword(String adminBootstrapPassword) { this.adminBootstrapPassword = adminBootstrapPassword; }
        public boolean isStrictSecretValidation() { return strictSecretValidation; }
        public void setStrictSecretValidation(boolean strictSecretValidation) { this.strictSecretValidation = strictSecretValidation; }
    }

    public static class Order {
        private long expireSeconds = 900;
        private long orphanReservationAgeSeconds = 45;
        private long rushConfirmTimeoutMs = 3000;

        public long getExpireSeconds() { return expireSeconds; }
        public void setExpireSeconds(long expireSeconds) { this.expireSeconds = expireSeconds; }
        public long getOrphanReservationAgeSeconds() { return orphanReservationAgeSeconds; }
        public void setOrphanReservationAgeSeconds(long orphanReservationAgeSeconds) { this.orphanReservationAgeSeconds = orphanReservationAgeSeconds; }
        public long getRushConfirmTimeoutMs() { return rushConfirmTimeoutMs; }
        public void setRushConfirmTimeoutMs(long rushConfirmTimeoutMs) { this.rushConfirmTimeoutMs = rushConfirmTimeoutMs; }
    }

    public static class RateLimit {
        private boolean enabled = true;
        private double readPerUserRps = 60;
        private int readPerUserBurst = 120;
        private double writePerUserRps = 20;
        private int writePerUserBurst = 40;
        private double authPerIpUserRps = 5;
        private int authPerIpUserBurst = 15;
        private double publicPerIpRps = 2000;
        private int publicPerIpBurst = 4000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public double getReadPerUserRps() { return readPerUserRps; }
        public void setReadPerUserRps(double readPerUserRps) { this.readPerUserRps = readPerUserRps; }
        public int getReadPerUserBurst() { return readPerUserBurst; }
        public void setReadPerUserBurst(int readPerUserBurst) { this.readPerUserBurst = readPerUserBurst; }
        public double getWritePerUserRps() { return writePerUserRps; }
        public void setWritePerUserRps(double writePerUserRps) { this.writePerUserRps = writePerUserRps; }
        public int getWritePerUserBurst() { return writePerUserBurst; }
        public void setWritePerUserBurst(int writePerUserBurst) { this.writePerUserBurst = writePerUserBurst; }
        public double getAuthPerIpUserRps() { return authPerIpUserRps; }
        public void setAuthPerIpUserRps(double authPerIpUserRps) { this.authPerIpUserRps = authPerIpUserRps; }
        public int getAuthPerIpUserBurst() { return authPerIpUserBurst; }
        public void setAuthPerIpUserBurst(int authPerIpUserBurst) { this.authPerIpUserBurst = authPerIpUserBurst; }
        public double getPublicPerIpRps() { return publicPerIpRps; }
        public void setPublicPerIpRps(double publicPerIpRps) { this.publicPerIpRps = publicPerIpRps; }
        public int getPublicPerIpBurst() { return publicPerIpBurst; }
        public void setPublicPerIpBurst(int publicPerIpBurst) { this.publicPerIpBurst = publicPerIpBurst; }
    }

    public static class Scheduling {
        private boolean enabled = true;
        private long outboxRelayMs = 1000;
        private long timeoutFallbackMs = 5000;
        private long reconciliationMs = 60000;
        private long alertCheckMs = 15000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public long getOutboxRelayMs() { return outboxRelayMs; }
        public void setOutboxRelayMs(long outboxRelayMs) { this.outboxRelayMs = outboxRelayMs; }
        public long getTimeoutFallbackMs() { return timeoutFallbackMs; }
        public void setTimeoutFallbackMs(long timeoutFallbackMs) { this.timeoutFallbackMs = timeoutFallbackMs; }
        public long getReconciliationMs() { return reconciliationMs; }
        public void setReconciliationMs(long reconciliationMs) { this.reconciliationMs = reconciliationMs; }
        public long getAlertCheckMs() { return alertCheckMs; }
        public void setAlertCheckMs(long alertCheckMs) { this.alertCheckMs = alertCheckMs; }
    }
}

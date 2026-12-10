package com.scenic.ticketing.concurrency;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live-cluster Java concurrency integration test (Failsafe *IT).
 * Enable via: LIVE_BASE_URL=http://localhost:8080 LIVE_ADMIN_TOKEN=<jwt> mvn -B verify
 */
@EnabledIfEnvironmentVariable(named = "LIVE_ADMIN_TOKEN", matches = ".+")
class HighConcurrencyVerificationIT {

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void concurrentFlashSaleNeverOversellsAcrossMultipleReplicas() throws Exception {
        String baseUrl = System.getenv().getOrDefault("LIVE_BASE_URL", "http://localhost:8080");
        String adminToken = System.getenv("LIVE_ADMIN_TOKEN");

        // 1. Provision isolated session with 50 tickets
        String slot = "JIT_" + UUID.randomUUID().toString().substring(0, 8);
        String createBody = mapper.writeValueAsString(Map.of(
                "spotId", 1,
                "ticketTypeId", 1,
                "visitDate", LocalDate.now().plusDays(25).toString(),
                "slotCode", slot,
                "startTime", "09:00:00",
                "endTime", "12:00:00",
                "basePriceCents", 6000,
                "totalStock", 50
        ));
        HttpResponse<String> createRes = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/admin/sessions"))
                        .header("Authorization", "Bearer " + adminToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(createRes.statusCode()).isEqualTo(201);
        long sessionId = mapper.readTree(createRes.body()).path("data").path("id").asLong();

        // 2. Register a fresh user for concurrency race
        String uname = "jit_" + UUID.randomUUID().toString().substring(0, 8);
        HttpResponse<String> regRes = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/register"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                                "username", uname,
                                "password", "StrongPass!2026"
                        )))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(regRes.statusCode()).isEqualTo(201);
        String userToken = mapper.readTree(regRes.body()).path("data").path("accessToken").asText();

        // 3. Fire 120 concurrent rush requests for 50 tickets (plus duplicate idempotency keys)
        int totalRequests = 120;
        List<Callable<Integer>> tasks = new ArrayList<>();
        String rushJson = mapper.writeValueAsString(Map.of(
                "sessionId", sessionId,
                "quantity", 1,
                "visitorName", "JavaConcurrentUser"
        ));
        for (int i = 0; i < totalRequests; i++) {
            String idemKey = "jit-" + slot + "-" + (i < 100 ? i : (i - 100)); // 20 exact duplicate retries
            tasks.add(() -> {
                HttpResponse<String> resp = http.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/orders/rush"))
                                .header("Authorization", "Bearer " + userToken)
                                .header("Idempotency-Key", idemKey)
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(rushJson))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                return resp.statusCode();
            });
        }

        int accepted202 = 0;
        int replay200 = 0;
        int soldOut409 = 0;
        int rateLimited429 = 0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> futures = pool.invokeAll(tasks);
            for (Future<Integer> f : futures) {
                int code = f.get();
                if (code == 202) accepted202++;
                else if (code == 200) replay200++;
                else if (code == 409) soldOut409++;
                else if (code == 429) rateLimited429++;
                else throw new AssertionError("Unexpected HTTP status: " + code);
            }
        }

        // Wait briefly for RabbitMQ persistence drain
        Thread.sleep(2000);
        HttpResponse<String> sessRes = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/sessions/" + sessionId)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode sessData = mapper.readTree(sessRes.body()).path("data");
        int total = sessData.path("totalStock").asInt();
        int available = sessData.path("availableStock").asInt();
        int reserved = sessData.path("reservedStock").asInt();
        int sold = sessData.path("soldStock").asInt();

        assertThat(accepted202).isLessThanOrEqualTo(50);
        assertThat(available).isGreaterThanOrEqualTo(0);
        assertThat(available + reserved + sold).isEqualTo(total);
        assertThat(accepted202 + replay200 + soldOut409 + rateLimited429).isEqualTo(totalRequests);
    }
}

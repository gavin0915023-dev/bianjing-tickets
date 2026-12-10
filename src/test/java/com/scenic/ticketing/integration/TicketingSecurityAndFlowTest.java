package com.scenic.ticketing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ticketing.catalog.ScenicSpotEntity;
import com.scenic.ticketing.catalog.ScenicSpotRepository;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketSessionRepository;
import com.scenic.ticketing.catalog.TicketTypeEntity;
import com.scenic.ticketing.catalog.TicketTypeRepository;
import com.scenic.ticketing.inventory.RedisStockService;
import com.scenic.ticketing.order.OrderDtos;
import com.scenic.ticketing.order.OrderPersistenceService;
import com.scenic.ticketing.order.OrderStatus;
import com.scenic.ticketing.order.TicketOrderRepository;
import com.scenic.ticketing.security.CryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketingSecurityAndFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ScenicSpotRepository spotRepository;

    @Autowired
    private TicketTypeRepository ticketTypeRepository;

    @Autowired
    private TicketSessionRepository sessionRepository;

    @Autowired
    private TicketOrderRepository orderRepository;

    @Autowired
    private OrderPersistenceService orderPersistenceService;

    @Autowired
    private CryptoService cryptoService;

    @MockitoBean
    private RedisStockService redisStockService;

    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    private TicketSessionEntity testSession;

    @BeforeEach
    void setupCatalog() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any())).thenAnswer(inv -> {
            // Throw so ReplayProtectionService exercises its real in-memory fallback nonce deduplication
            throw new RuntimeException("Simulated offline Redis in unit/slice test");
        });
        when(redisStockService.getCachedStocksBatch(any())).thenReturn(Map.of());
        when(redisStockService.getCachedStock(anyLong())).thenReturn(null);
        when(redisStockService.countInFlightQuantity(anyLong())).thenReturn(0);

        if (spotRepository.count() == 0) {
            ScenicSpotEntity spot = new ScenicSpotEntity();
            spot.setCode("TEST_SPOT");
            spot.setName("Test Palace");
            spot.setCity("Beijing");
            spot.setDailyCapacity(1000);
            spot.setStatus("ACTIVE");
            spot = spotRepository.save(spot);

            TicketTypeEntity tt = new TicketTypeEntity();
            tt.setSpotId(spot.getId());
            tt.setCode("TEST_ADULT");
            tt.setName("Adult");
            tt.setBasePriceCents(6000L);
            tt.setMaxPerOrder(5);
            tt.setStatus("ACTIVE");
            tt = ticketTypeRepository.save(tt);

            TicketSessionEntity s = new TicketSessionEntity();
            s.setSpotId(spot.getId());
            s.setTicketTypeId(tt.getId());
            s.setVisitDate(LocalDate.now());
            s.setSlotCode("MORNING_08_12");
            s.setStartTime(LocalTime.of(8, 0));
            s.setEndTime(LocalTime.of(12, 0));
            s.setBasePriceCents(6000L);
            s.setCurrentPriceCents(6000L);
            s.setTotalStock(100);
            s.setAvailableStock(100);
            s.setReservedStock(0);
            s.setSoldStock(0);
            s.setSaleStatus("ON_SALE");
            testSession = sessionRepository.save(s);
        } else {
            testSession = sessionRepository.findAll().getFirst();
        }
    }

    private String registerAndGetToken(String username, String phone) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "username", username,
                "password", "StrongPass!2026",
                "phone", phone,
                "email", username + "@example.com"
        ));
        MvcResult res = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.user.role").value("USER"))
                .andExpect(jsonPath("$.data.user.passwordHash").doesNotExist())
                .andReturn();
        JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
        return node.path("data").path("accessToken").asText();
    }

    private Long extractUserId(String token) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("id").asLong();
    }

    @Test
    void endToEndPaymentDuplicateCallbackReplayAttackIdorAndRefundIdempotency() throws Exception {
        String tokenA = registerAndGetToken("alice_" + UUID.randomUUID().toString().substring(0, 6), "13811112222");
        String tokenB = registerAndGetToken("bob_" + UUID.randomUUID().toString().substring(0, 6), "13911112222");
        Long userAId = extractUserId(tokenA);

        int initialAvail = sessionRepository.findById(testSession.getId()).orElseThrow().getAvailableStock();

        // 1. Persist order atomically (Stage 2)
        String orderNo = "ORD_IT_" + UUID.randomUUID().toString().substring(0, 8);
        String token = "RSV_IT_" + UUID.randomUUID().toString().substring(0, 8);
        var msg = new OrderDtos.OrderCreateMessage(
                orderNo, token, userAId, testSession.getSpotId(), testSession.getTicketTypeId(),
                testSession.getId(), 2, 6000L, "idem-" + orderNo, "Alice", null, null, 900, Instant.now());
        var persisted = orderPersistenceService.persistOrder(msg);
        assertThat(persisted.order().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(persisted.order().getTotalAmountCents()).isEqualTo(12000L);

        // Duplicate persistence delivery must be idempotent and never double-deduct stock
        var redelivered = orderPersistenceService.persistOrder(msg);
        assertThat(redelivered.alreadyExisted()).isTrue();
        var afterReserve = sessionRepository.findById(testSession.getId()).orElseThrow();
        assertThat(afterReserve.getAvailableStock()).isEqualTo(initialAvail - 2);
        assertThat(afterReserve.getReservedStock()).isGreaterThanOrEqualTo(2);

        // 2. IDOR / BOLA check: User B MUST NOT read, cancel, pay, or refund User A's order!
        mockMvc.perform(get("/api/v1/orders/" + orderNo)
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/orders/" + orderNo + "/cancel")
                        .header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/payments")
                        .header("Authorization", "Bearer " + tokenB)
                        .header("Idempotency-Key", "pay-idor-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("orderNo", orderNo, "channel", "MOCK_ALIPAY"))))
                .andExpect(status().isForbidden());

        // 3. Regular user cannot access admin endpoints
        mockMvc.perform(get("/api/v1/admin/audit-logs")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isForbidden());

        // 4. User A initiates payment
        MvcResult payRes = mockMvc.perform(post("/api/v1/payments")
                        .header("Authorization", "Bearer " + tokenA)
                        .header("Idempotency-Key", "pay-a-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("orderNo", orderNo, "channel", "MOCK_ALIPAY"))))
                .andExpect(status().isCreated())
                .andReturn();
        String paymentNo = objectMapper.readTree(payRes.getResponse().getContentAsString())
                .path("data").path("paymentNo").asText();

        // 5. Invalid HMAC signature MUST be rejected (401)
        String cbBody = objectMapper.writeValueAsString(Map.of(
                "paymentNo", paymentNo,
                "orderNo", orderNo,
                "providerTradeNo", "GW_" + orderNo,
                "amountCents", 12000L,
                "result", "SUCCESS"
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/api/v1/payments/callback")
                        .header("X-Pay-Timestamp", ts)
                        .header("X-Pay-Nonce", "nonce-bad-sig")
                        .header("X-Pay-Signature", "0000000000000000bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isUnauthorized());

        // 6. Valid HMAC payment callback settles order -> PAID
        String nonce1 = "nonce-ok-" + UUID.randomUUID();
        String sig1 = cryptoService.signPaymentCallback(ts, nonce1, cbBody);
        mockMvc.perform(post("/api/v1/payments/callback")
                        .header("X-Pay-Timestamp", ts)
                        .header("X-Pay-Nonce", nonce1)
                        .header("X-Pay-Signature", sig1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderStatus").value("PAID"))
                .andExpect(jsonPath("$.data.idempotentDuplicate").value(false));

        // 7. Exact HTTP Replay (same nonce) MUST be rejected with 409 REPLAY_DETECTED
        mockMvc.perform(post("/api/v1/payments/callback")
                        .header("X-Pay-Timestamp", ts)
                        .header("X-Pay-Nonce", nonce1)
                        .header("X-Pay-Signature", sig1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPLAY_DETECTED"));

        // 8. Legitimate gateway retry (new nonce, same providerTradeNo) -> idempotent 200, no double credit
        String nonce2 = "nonce-retry-" + UUID.randomUUID();
        String sig2 = cryptoService.signPaymentCallback(ts, nonce2, cbBody);
        mockMvc.perform(post("/api/v1/payments/callback")
                        .header("X-Pay-Timestamp", ts)
                        .header("X-Pay-Nonce", nonce2)
                        .header("X-Pay-Signature", sig2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.idempotentDuplicate").value(true));

        // 9. Cannot cancel PAID order
        mockMvc.perform(post("/api/v1/orders/" + orderNo + "/cancel")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        // 10. Refund + Duplicate Refund Idempotency (stock restored ONCE!)
        mockMvc.perform(post("/api/v1/orders/" + orderNo + "/refund")
                        .header("Authorization", "Bearer " + tokenA)
                        .header("Idempotency-Key", "rfd-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Schedule changed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.idempotentReplay").value(false));

        mockMvc.perform(post("/api/v1/orders/" + orderNo + "/refund")
                        .header("Authorization", "Bearer " + tokenA)
                        .header("Idempotency-Key", "rfd-2-duplicate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Duplicate refund click\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.idempotentReplay").value(true));

        // Stock must equal initialAvail (conservation invariant!)
        var finalSession = sessionRepository.findById(testSession.getId()).orElseThrow();
        assertThat(finalSession.getAvailableStock()).isEqualTo(initialAvail);
        assertThat(finalSession.getAvailableStock() + finalSession.getReservedStock() + finalSession.getSoldStock())
                .isEqualTo(finalSession.getTotalStock());
    }

    @Test
    void latePaymentCallbackOnCancelledOrderDoesNotResurrectOrderOrOversell() throws Exception {
        String tokenA = registerAndGetToken("carol_" + UUID.randomUUID().toString().substring(0, 6), "13711112222");
        Long userAId = extractUserId(tokenA);
        int initialAvail = sessionRepository.findById(testSession.getId()).orElseThrow().getAvailableStock();

        String orderNo = "ORD_LATE_" + UUID.randomUUID().toString().substring(0, 8);
        var msg = new OrderDtos.OrderCreateMessage(
                orderNo, "RSV_" + orderNo, userAId, testSession.getSpotId(), testSession.getTicketTypeId(),
                testSession.getId(), 1, 6000L, "idem-" + orderNo, "Carol", null, null, 900, Instant.now());
        orderPersistenceService.persistOrder(msg);

        // User cancels order first -> stock restored
        mockMvc.perform(post("/api/v1/orders/" + orderNo + "/cancel")
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        // Late payment callback arrives AFTER cancel
        String cbBody = objectMapper.writeValueAsString(Map.of(
                "paymentNo", "PAY_LATE_" + orderNo,
                "orderNo", orderNo,
                "providerTradeNo", "GW_LATE_" + orderNo,
                "amountCents", 6000L,
                "result", "SUCCESS"
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String nonce = "nonce-late-" + UUID.randomUUID();
        String sig = cryptoService.signPaymentCallback(ts, nonce, cbBody);

        mockMvc.perform(post("/api/v1/payments/callback")
                        .header("X-Pay-Timestamp", ts)
                        .header("X-Pay-Nonce", nonce)
                        .header("X-Pay-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(cbBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.data.paymentStatus").value("LATE_REFUND_REQUIRED"))
                .andExpect(jsonPath("$.data.lateRefundTriggered").value(true));

        // Verify order stayed CANCELLED and stock conservation holds
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        var finalSession = sessionRepository.findById(testSession.getId()).orElseThrow();
        assertThat(finalSession.getAvailableStock()).isEqualTo(initialAvail);
    }

    @Test
    void sqlInjectionAttemptInLoginIsSafelyNeutralized() throws Exception {
        String sqliBody = objectMapper.writeValueAsString(Map.of(
                "username", "admin' OR '1'='1' -- ",
                "password", "anything123"
        ));
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sqliBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}

package com.scenic.ticketing.order;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class OrderDtos {

    private OrderDtos() {}

    public record RushOrderRequest(
            @NotNull(message = "sessionId is required")
            Long sessionId,

            @NotNull(message = "quantity is required")
            @Min(value = 1, message = "quantity must be >= 1")
            @Max(value = 10, message = "quantity must be <= 10")
            Integer quantity,

            @NotBlank(message = "visitorName is required")
            @Size(min = 1, max = 64, message = "visitorName must be 1-64 chars")
            String visitorName,

            @Pattern(regexp = "^[0-9A-Za-z]{6,32}$", message = "visitorIdNo format invalid")
            String visitorIdNo,

            @Min(value = 5, message = "customExpireSeconds must be >= 5")
            @Max(value = 3600, message = "customExpireSeconds must be <= 3600")
            Long customExpireSeconds
    ) {}

    public record RushAcceptedResponse(
            String orderNo,
            String reservationToken,
            String status,
            Long sessionId,
            Integer quantity,
            Long unitPriceCents,
            Long totalAmountCents,
            String totalAmountYuan,
            String pollUrl,
            boolean idempotentReplay
    ) {}

    public record OrderCreateMessage(
            String orderNo,
            String reservationToken,
            Long userId,
            Long spotId,
            Long ticketTypeId,
            Long sessionId,
            Integer quantity,
            Long unitPriceCents,
            String idempotencyKey,
            String visitorName,
            String visitorIdEncrypted,
            String visitorIdMasked,
            long expireSeconds,
            Instant createdAt
    ) {}

    public record OrderTimeoutMessage(
            String orderNo,
            Instant scheduledAt
    ) {}

    public record OrderView(
            String orderNo,
            Long userId,
            Long spotId,
            Long ticketTypeId,
            Long sessionId,
            Integer quantity,
            Long unitPriceCents,
            Long totalAmountCents,
            String totalAmountYuan,
            Long paidAmountCents,
            Long refundedAmountCents,
            String status,
            String visitorName,
            String visitorIdMasked,
            String failureReason,
            Instant expireAt,
            Instant paidAt,
            Instant cancelledAt,
            Instant refundedAt,
            Instant createdAt
    ) {}
}

package com.scenic.ticketing.refund;

import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class RefundDtos {

    private RefundDtos() {}

    public record RefundRequest(
            @Size(max = 255, message = "reason must be <= 255 chars")
            String reason
    ) {}

    public record RefundView(
            String refundNo,
            String orderNo,
            String paymentNo,
            Long userId,
            Long amountCents,
            String amountYuan,
            String reason,
            String status,
            String providerRefundNo,
            Instant refundedAt,
            Instant createdAt,
            boolean idempotentReplay
    ) {}
}

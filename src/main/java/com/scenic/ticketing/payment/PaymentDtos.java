package com.scenic.ticketing.payment;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class PaymentDtos {

    private PaymentDtos() {}

    public record InitiatePaymentRequest(
            @NotBlank(message = "orderNo is required")
            @Size(max = 40)
            String orderNo,

            @NotBlank(message = "channel is required")
            @Pattern(regexp = "^(MOCK_ALIPAY|MOCK_WECHAT|MOCK_CARD)$", message = "unsupported payment channel")
            String channel
    ) {}

    public record PaymentCallbackRequest(
            @NotBlank(message = "paymentNo is required")
            String paymentNo,

            @NotBlank(message = "orderNo is required")
            String orderNo,

            @NotBlank(message = "providerTradeNo is required")
            @Size(max = 64)
            String providerTradeNo,

            @NotNull(message = "amountCents is required")
            @Min(value = 1, message = "amountCents must be positive")
            Long amountCents,

            @NotBlank(message = "result is required")
            @Pattern(regexp = "^(SUCCESS|FAILED)$", message = "result must be SUCCESS or FAILED")
            String result
    ) {}

    public record PaymentView(
            String paymentNo,
            String orderNo,
            Long userId,
            String channel,
            String providerTradeNo,
            Long amountCents,
            String amountYuan,
            String status,
            Instant paidAt,
            Instant createdAt
    ) {}

    public record CallbackAck(
            String paymentNo,
            String orderNo,
            String paymentStatus,
            String orderStatus,
            boolean idempotentDuplicate,
            boolean lateRefundTriggered
    ) {}
}

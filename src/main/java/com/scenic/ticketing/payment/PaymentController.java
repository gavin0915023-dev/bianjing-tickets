package com.scenic.ticketing.payment;

import com.scenic.ticketing.common.api.ApiResponse;
import com.scenic.ticketing.common.api.PageResult;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.RateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<PaymentDtos.PaymentView>> initiatePayment(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody PaymentDtos.InitiatePaymentRequest request,
            HttpServletRequest httpRequest) {
        var view = paymentService.initiatePayment(authUser, idempotencyKey, request, RateLimitFilter.extractClientIp(httpRequest));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(view));
    }

    @PostMapping("/callback")
    public ApiResponse<PaymentDtos.CallbackAck> asyncCallback(
            @RequestHeader(value = "X-Pay-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Pay-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Pay-Signature", required = false) String signature,
            @RequestBody String rawBody,
            HttpServletRequest httpRequest) {
        var ack = paymentService.processAsyncCallback(rawBody, timestamp, nonce, signature,
                RateLimitFilter.extractClientIp(httpRequest));
        return ApiResponse.ok(ack);
    }

    @GetMapping
    public ApiResponse<PageResult<PaymentDtos.PaymentView>> listMyPayments(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(paymentService.listMyPayments(authUser, page, size));
    }

    @GetMapping("/{paymentNo}")
    public ApiResponse<PaymentDtos.PaymentView> getPayment(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable String paymentNo,
            HttpServletRequest httpRequest) {
        return ApiResponse.ok(paymentService.getPayment(paymentNo, authUser, RateLimitFilter.extractClientIp(httpRequest)));
    }
}

package com.scenic.ticketing.refund;

import com.scenic.ticketing.common.api.ApiResponse;
import com.scenic.ticketing.common.api.PageResult;
import com.scenic.ticketing.security.AuthUser;
import com.scenic.ticketing.security.RateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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
@RequestMapping("/api/v1")
public class RefundController {

    private final RefundService refundService;

    public RefundController(RefundService refundService) {
        this.refundService = refundService;
    }

    @PostMapping("/orders/{orderNo}/refund")
    public ApiResponse<RefundDtos.RefundView> refundOrder(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable String orderNo,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody(required = false) RefundDtos.RefundRequest request,
            HttpServletRequest httpRequest) {
        var view = refundService.refundOrder(orderNo, authUser, idempotencyKey, request,
                RateLimitFilter.extractClientIp(httpRequest));
        return ApiResponse.ok(view);
    }

    @GetMapping("/refunds")
    public ApiResponse<PageResult<RefundDtos.RefundView>> listMyRefunds(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(refundService.listMyRefunds(authUser, page, size));
    }
}

package com.scenic.ticketing.order;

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
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final OrderRushService orderRushService;
    private final OrderLifecycleService orderLifecycleService;

    public OrderController(OrderRushService orderRushService,
                           OrderLifecycleService orderLifecycleService) {
        this.orderRushService = orderRushService;
        this.orderLifecycleService = orderLifecycleService;
    }

    @PostMapping("/rush")
    public ResponseEntity<ApiResponse<OrderDtos.RushAcceptedResponse>> rushOrder(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderDtos.RushOrderRequest request) {
        var accepted = orderRushService.acceptRushOrder(authUser, idempotencyKey, request);
        HttpStatus status = accepted.idempotentReplay() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(ApiResponse.ok(accepted));
    }

    @GetMapping
    public ApiResponse<PageResult<OrderDtos.OrderView>> listMyOrders(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(orderLifecycleService.listMyOrders(authUser, page, size));
    }

    @GetMapping("/{orderNo}")
    public ApiResponse<OrderDtos.OrderView> getOrder(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable String orderNo,
            HttpServletRequest httpRequest) {
        return ApiResponse.ok(orderLifecycleService.getOrder(orderNo, authUser, RateLimitFilter.extractClientIp(httpRequest)));
    }

    @PostMapping("/{orderNo}/cancel")
    public ApiResponse<OrderDtos.OrderView> cancelOrder(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable String orderNo,
            HttpServletRequest httpRequest) {
        return ApiResponse.ok(orderLifecycleService.cancelOrder(orderNo, authUser, RateLimitFilter.extractClientIp(httpRequest)));
    }
}

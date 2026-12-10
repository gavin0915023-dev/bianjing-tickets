package com.scenic.ticketing.order;

import java.util.EnumSet;
import java.util.Set;

/**
 * Strict finite state machine for ticket orders.
 * Terminal states (CANCELLED, EXPIRED, REFUNDED, FAILED) have zero outgoing transitions.
 */
public enum OrderStatus {
    ACCEPTED,
    PENDING_PAYMENT,
    PAID,
    CANCELLED,
    EXPIRED,
    REFUND_PENDING,
    REFUNDED,
    FAILED;

    public Set<OrderStatus> allowedTargets() {
        return switch (this) {
            case ACCEPTED -> EnumSet.of(PENDING_PAYMENT, FAILED);
            case PENDING_PAYMENT -> EnumSet.of(PAID, CANCELLED, EXPIRED);
            case PAID -> EnumSet.of(REFUND_PENDING, REFUNDED);
            case REFUND_PENDING -> EnumSet.of(REFUNDED);
            case CANCELLED, EXPIRED, REFUNDED, FAILED -> EnumSet.noneOf(OrderStatus.class);
        };
    }

    public boolean canTransitionTo(OrderStatus target) {
        return target != null && allowedTargets().contains(target);
    }

    public boolean isTerminal() {
        return allowedTargets().isEmpty();
    }
}

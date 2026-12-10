package com.scenic.ticketing.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface TicketOrderRepository extends JpaRepository<TicketOrderEntity, Long> {

    Optional<TicketOrderEntity> findByOrderNo(String orderNo);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM TicketOrderEntity o WHERE o.orderNo = :orderNo")
    Optional<TicketOrderEntity> findByOrderNoForUpdate(@Param("orderNo") String orderNo);

    Optional<TicketOrderEntity> findByReservationToken(String reservationToken);

    Optional<TicketOrderEntity> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    boolean existsByReservationToken(String reservationToken);

    Page<TicketOrderEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    @Query(value = """
            SELECT order_no FROM ticket_orders
            WHERE status = 'PENDING_PAYMENT' AND expire_at <= :now
            ORDER BY expire_at ASC
            LIMIT :limit
            """, nativeQuery = true)
    List<String> findExpiredPendingOrderNos(@Param("now") Instant now, @Param("limit") int limit);

    @Query(value = """
            SELECT COALESCE(SUM(quantity), 0)
            FROM ticket_orders
            WHERE session_id = :sessionId AND status = :status
            """, nativeQuery = true)
    long sumQuantityBySessionIdAndStatus(@Param("sessionId") Long sessionId, @Param("status") String status);

    @Query(value = """
            SELECT COALESCE(SUM(quantity), 0)
            FROM ticket_orders
            WHERE session_id = :sessionId AND status IN ('PAID', 'REFUND_PENDING')
            """, nativeQuery = true)
    long sumSoldQuantityBySessionId(@Param("sessionId") Long sessionId);

    long countByStatus(OrderStatus status);
}

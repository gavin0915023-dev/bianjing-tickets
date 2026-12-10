package com.scenic.ticketing.refund;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface RefundRecordRepository extends JpaRepository<RefundRecordEntity, Long> {
    Optional<RefundRecordEntity> findByOrderNo(String orderNo);
    Optional<RefundRecordEntity> findByRefundNo(String refundNo);
    Optional<RefundRecordEntity> findByOrderNoAndIdempotencyKey(String orderNo, String idempotencyKey);
    Page<RefundRecordEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);
    long countByStatus(RefundStatus status);
}

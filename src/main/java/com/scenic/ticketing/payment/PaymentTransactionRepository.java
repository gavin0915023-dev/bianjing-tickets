package com.scenic.ticketing.payment;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransactionEntity, Long> {
    Optional<PaymentTransactionEntity> findByPaymentNo(String paymentNo);
    Optional<PaymentTransactionEntity> findByProviderTradeNo(String providerTradeNo);
    Optional<PaymentTransactionEntity> findByOrderNoAndIdempotencyKey(String orderNo, String idempotencyKey);
    List<PaymentTransactionEntity> findByOrderNoOrderByIdDesc(String orderNo);
    Optional<PaymentTransactionEntity> findFirstByOrderNoAndStatusOrderByIdDesc(String orderNo, PaymentStatus status);
    Page<PaymentTransactionEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);
    long countByStatus(PaymentStatus status);
}

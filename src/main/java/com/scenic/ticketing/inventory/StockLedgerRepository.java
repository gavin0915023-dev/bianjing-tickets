package com.scenic.ticketing.inventory;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface StockLedgerRepository extends JpaRepository<StockLedgerEntity, Long> {
    boolean existsByReservationTokenAndChangeType(String reservationToken, String changeType);
    List<StockLedgerEntity> findByOrderNoOrderByIdAsc(String orderNo);
}

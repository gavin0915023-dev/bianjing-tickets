package com.scenic.ticketing.reconciliation;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReconciliationRunRepository extends JpaRepository<ReconciliationRunEntity, Long> {
    Page<ReconciliationRunEntity> findAllByOrderByStartedAtDesc(Pageable pageable);
}

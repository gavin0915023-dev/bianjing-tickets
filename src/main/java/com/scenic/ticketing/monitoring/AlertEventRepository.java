package com.scenic.ticketing.monitoring;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AlertEventRepository extends JpaRepository<AlertEventEntity, Long> {
    Page<AlertEventEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);
    List<AlertEventEntity> findByStatusOrderByCreatedAtDesc(String status);
    long countByStatus(String status);
}

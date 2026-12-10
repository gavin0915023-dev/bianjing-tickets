package com.scenic.ticketing.reconciliation;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ReconciliationIssueRepository extends JpaRepository<ReconciliationIssueEntity, Long> {
    List<ReconciliationIssueEntity> findByRunNoOrderByIdAsc(String runNo);
    long countByRepairedFalse();
}

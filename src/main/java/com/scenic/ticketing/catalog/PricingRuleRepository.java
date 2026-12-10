package com.scenic.ticketing.catalog;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PricingRuleRepository extends JpaRepository<PricingRuleEntity, Long> {
    List<PricingRuleEntity> findByActiveTrueOrderByPriorityAscIdAsc();
}

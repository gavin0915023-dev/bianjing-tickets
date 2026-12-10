package com.scenic.ticketing.catalog;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TicketTypeRepository extends JpaRepository<TicketTypeEntity, Long> {
    List<TicketTypeEntity> findBySpotIdAndStatusOrderByIdAsc(Long spotId, String status);
}

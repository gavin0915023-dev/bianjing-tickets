package com.scenic.ticketing.catalog;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ScenicSpotRepository extends JpaRepository<ScenicSpotEntity, Long> {
    List<ScenicSpotEntity> findByStatusOrderByIdAsc(String status);
    List<ScenicSpotEntity> findByCityAndStatusOrderByIdAsc(String city, String status);
}

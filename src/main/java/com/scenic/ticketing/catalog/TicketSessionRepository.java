package com.scenic.ticketing.catalog;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;

public interface TicketSessionRepository extends JpaRepository<TicketSessionEntity, Long> {

    List<TicketSessionEntity> findBySpotIdAndVisitDateOrderByStartTimeAscTicketTypeIdAsc(Long spotId, LocalDate visitDate);

    List<TicketSessionEntity> findBySpotIdAndVisitDateAndTicketTypeIdOrderByStartTimeAsc(
            Long spotId, LocalDate visitDate, Long ticketTypeId);

    List<TicketSessionEntity> findByVisitDateBetweenOrderByVisitDateAscStartTimeAsc(LocalDate from, LocalDate to);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET available_stock = available_stock - :qty,
                reserved_stock = reserved_stock + :qty,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
              AND available_stock >= :qty
              AND sale_status = 'ON_SALE'
            """, nativeQuery = true)
    int reserveStock(@Param("id") Long id, @Param("qty") int qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET reserved_stock = reserved_stock - :qty,
                sold_stock = sold_stock + :qty,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
              AND reserved_stock >= :qty
            """, nativeQuery = true)
    int confirmSold(@Param("id") Long id, @Param("qty") int qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET available_stock = available_stock + :qty,
                reserved_stock = reserved_stock - :qty,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
              AND reserved_stock >= :qty
            """, nativeQuery = true)
    int releaseReserved(@Param("id") Long id, @Param("qty") int qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET available_stock = available_stock + :qty,
                sold_stock = sold_stock - :qty,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
              AND sold_stock >= :qty
            """, nativeQuery = true)
    int releaseSold(@Param("id") Long id, @Param("qty") int qty);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET total_stock = total_stock + :delta,
                available_stock = available_stock + :delta,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
              AND total_stock + :delta >= 0
              AND available_stock + :delta >= 0
            """, nativeQuery = true)
    int adjustStock(@Param("id") Long id, @Param("delta") int delta);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ticket_sessions
            SET current_price_cents = :priceCents,
                version = version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = :id
            """, nativeQuery = true)
    int updateCurrentPrice(@Param("id") Long id, @Param("priceCents") long priceCents);
}

package com.scenic.ticketing.catalog;

import java.time.LocalDate;
import java.time.LocalTime;

public final class CatalogDtos {

    private CatalogDtos() {}

    public record SpotView(
            Long id,
            String code,
            String name,
            String city,
            String address,
            String description,
            Integer dailyCapacity,
            String status
    ) {}

    public record TicketTypeView(
            Long id,
            Long spotId,
            String code,
            String name,
            Long basePriceCents,
            String basePriceYuan,
            Integer maxPerOrder,
            String refundPolicy,
            String status
    ) {}

    public record SessionView(
            Long id,
            Long spotId,
            Long ticketTypeId,
            LocalDate visitDate,
            String slotCode,
            LocalTime startTime,
            LocalTime endTime,
            Long basePriceCents,
            Long currentPriceCents,
            String currentPriceYuan,
            Integer totalStock,
            Integer availableStock,
            Integer reservedStock,
            Integer soldStock,
            String saleStatus
    ) {}
}

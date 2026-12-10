package com.scenic.ticketing.admin;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.time.LocalTime;

public final class AdminDtos {

    private AdminDtos() {}

    public record CreateSessionRequest(
            @NotNull Long spotId,
            @NotNull Long ticketTypeId,
            @NotNull LocalDate visitDate,
            @NotBlank @Size(max = 32) String slotCode,
            @NotNull LocalTime startTime,
            @NotNull LocalTime endTime,
            @NotNull @Min(0) Long basePriceCents,
            @NotNull @Min(0) @Max(1000000) Integer totalStock
    ) {}

    public record AdjustStockRequest(
            @NotNull Integer delta,
            @Size(max = 255) String reason
    ) {}

    public record UpdateSessionStatusRequest(
            @NotBlank @Pattern(regexp = "^(ON_SALE|PAUSED|SOLD_OUT|CLOSED)$") String saleStatus
    ) {}

    public record CreatePricingRuleRequest(
            Long spotId,
            Long ticketTypeId,
            @NotBlank @Size(max = 128) String ruleName,
            @NotBlank @Pattern(regexp = "^(OCCUPANCY_SURGE|WEEKEND_MULTIPLIER|DATE_RANGE|FIXED_OVERRIDE)$") String ruleType,
            @Min(0) @Max(100) Integer minOccupancyPct,
            @Min(1000) @Max(50000) Integer multiplierBps,
            @Min(0) Long fixedPriceCents,
            @NotNull Integer priority,
            LocalDate effectiveFrom,
            LocalDate effectiveTo
    ) {}

    public record UpdateUserRoleRequest(
            @NotBlank @Pattern(regexp = "^(USER|ADMIN|AUDITOR)$") String role,
            @NotBlank @Pattern(regexp = "^(ACTIVE|DISABLED)$") String status
    ) {}
}

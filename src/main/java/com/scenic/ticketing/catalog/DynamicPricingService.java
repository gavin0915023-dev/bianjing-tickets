package com.scenic.ticketing.catalog;

import com.scenic.ticketing.common.money.MoneyUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

/**
 * Pure integer basis-point dynamic pricing engine.
 * Supports FIXED_OVERRIDE, DATE_RANGE, OCCUPANCY_SURGE, and WEEKEND_MULTIPLIER.
 */
@Service
public class DynamicPricingService {

    private final PricingRuleRepository pricingRuleRepository;
    private final TicketSessionRepository sessionRepository;

    public DynamicPricingService(PricingRuleRepository pricingRuleRepository,
                                 TicketSessionRepository sessionRepository) {
        this.pricingRuleRepository = pricingRuleRepository;
        this.sessionRepository = sessionRepository;
    }

    public long calculatePriceCents(TicketSessionEntity session, List<PricingRuleEntity> activeRules) {
        long base = session.getBasePriceCents();
        int occupancyPct = computeOccupancyPct(session);
        LocalDate visitDate = session.getVisitDate();
        boolean isWeekend = visitDate.getDayOfWeek() == DayOfWeek.SATURDAY
                || visitDate.getDayOfWeek() == DayOfWeek.SUNDAY;

        for (PricingRuleEntity rule : activeRules) {
            if (!Boolean.TRUE.equals(rule.getActive())) {
                continue;
            }
            if (rule.getSpotId() != null && !rule.getSpotId().equals(session.getSpotId())) {
                continue;
            }
            if (rule.getTicketTypeId() != null && !rule.getTicketTypeId().equals(session.getTicketTypeId())) {
                continue;
            }
            if (rule.getEffectiveFrom() != null && visitDate.isBefore(rule.getEffectiveFrom())) {
                continue;
            }
            if (rule.getEffectiveTo() != null && visitDate.isAfter(rule.getEffectiveTo())) {
                continue;
            }

            switch (rule.getRuleType()) {
                case "FIXED_OVERRIDE" -> {
                    if (rule.getFixedPriceCents() != null && rule.getFixedPriceCents() >= 0) {
                        return rule.getFixedPriceCents();
                    }
                }
                case "OCCUPANCY_SURGE" -> {
                    int threshold = rule.getMinOccupancyPct() != null ? rule.getMinOccupancyPct() : 100;
                    if (occupancyPct >= threshold) {
                        return MoneyUtils.applyBasisPoints(base, rule.getMultiplierBps());
                    }
                }
                case "DATE_RANGE" -> {
                    return MoneyUtils.applyBasisPoints(base, rule.getMultiplierBps());
                }
                case "WEEKEND_MULTIPLIER" -> {
                    if (isWeekend) {
                        return MoneyUtils.applyBasisPoints(base, rule.getMultiplierBps());
                    }
                }
                default -> {
                    // Ignore unknown rule types safely
                }
            }
        }
        return base;
    }

    public int computeOccupancyPct(TicketSessionEntity session) {
        if (session.getTotalStock() == null || session.getTotalStock() <= 0) {
            return 0;
        }
        long occupied = (long) session.getReservedStock() + (long) session.getSoldStock();
        return (int) Math.min(100L, (occupied * 100L) / session.getTotalStock());
    }

    @Transactional
    public int recalculateAllActiveSessions() {
        List<PricingRuleEntity> rules = pricingRuleRepository.findByActiveTrueOrderByPriorityAscIdAsc();
        List<TicketSessionEntity> sessions = sessionRepository.findAll();
        int updated = 0;
        for (TicketSessionEntity s : sessions) {
            if (!"ON_SALE".equals(s.getSaleStatus())) {
                continue;
            }
            long nextPrice = calculatePriceCents(s, rules);
            if (nextPrice != s.getCurrentPriceCents()) {
                sessionRepository.updateCurrentPrice(s.getId(), nextPrice);
                updated++;
            }
        }
        return updated;
    }
}

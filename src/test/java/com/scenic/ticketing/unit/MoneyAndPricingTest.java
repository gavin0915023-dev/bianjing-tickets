package com.scenic.ticketing.unit;

import com.scenic.ticketing.catalog.DynamicPricingService;
import com.scenic.ticketing.catalog.PricingRuleEntity;
import com.scenic.ticketing.catalog.TicketSessionEntity;
import com.scenic.ticketing.catalog.TicketTypeEntity;
import com.scenic.ticketing.common.money.MoneyUtils;
import com.scenic.ticketing.order.TicketOrderEntity;
import com.scenic.ticketing.payment.PaymentTransactionEntity;
import com.scenic.ticketing.refund.RefundRecordEntity;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyAndPricingTest {

    @Test
    void exactIntegerCentsMultiplicationAndFormatting() {
        assertThat(MoneyUtils.multiplyExact(1999L, 3)).isEqualTo(5997L);
        assertThat(MoneyUtils.formatYuan(5997L)).isEqualTo("59.97");
        assertThat(MoneyUtils.centsToYuan(1L)).isEqualByComparingTo(new BigDecimal("0.01"));
        assertThat(MoneyUtils.applyBasisPoints(6000L, 11500)).isEqualTo(6900L);
        // Half-up rounding check: 333 * 11500 / 10000 = 382.95 -> 383
        assertThat(MoneyUtils.applyBasisPoints(333L, 11500)).isEqualTo(383L);
        // Overflow protection
        assertThatThrownBy(() -> MoneyUtils.multiplyExact(Long.MAX_VALUE / 2, 3))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void noFloatingPointFieldsInFinancialEntities() {
        List<Class<?>> financialEntities = List.of(
                TicketOrderEntity.class,
                PaymentTransactionEntity.class,
                RefundRecordEntity.class,
                TicketSessionEntity.class,
                TicketTypeEntity.class,
                PricingRuleEntity.class
        );
        for (Class<?> clazz : financialEntities) {
            for (Field field : clazz.getDeclaredFields()) {
                Class<?> type = field.getType();
                assertThat(type)
                        .withFailMessage("Forbidden floating-point field %s.%s", clazz.getSimpleName(), field.getName())
                        .isNotIn(float.class, Float.class, double.class, Double.class);
            }
        }
    }

    @Test
    void dynamicPricingEvaluatesPriorityCorrectly() {
        DynamicPricingService svc = new DynamicPricingService(null, null);

        TicketSessionEntity session = new TicketSessionEntity();
        session.setSpotId(1L);
        session.setTicketTypeId(1L);
        session.setVisitDate(LocalDate.of(2026, 12, 12)); // Saturday
        session.setBasePriceCents(10000L);
        session.setTotalStock(100);
        session.setAvailableStock(15);
        session.setReservedStock(35);
        session.setSoldStock(50); // 85% occupied

        PricingRuleEntity highOccupancy = new PricingRuleEntity();
        highOccupancy.setRuleType("OCCUPANCY_SURGE");
        highOccupancy.setMinOccupancyPct(80);
        highOccupancy.setMultiplierBps(12500);
        highOccupancy.setPriority(10);
        highOccupancy.setActive(true);

        PricingRuleEntity weekend = new PricingRuleEntity();
        weekend.setRuleType("WEEKEND_MULTIPLIER");
        weekend.setMultiplierBps(11000);
        weekend.setPriority(20);
        weekend.setActive(true);

        assertThat(svc.calculatePriceCents(session, List.of(highOccupancy, weekend))).isEqualTo(12500L);

        // Lower occupancy falls through to weekend rule
        session.setAvailableStock(80);
        session.setReservedStock(10);
        session.setSoldStock(10); // 20% occupied
        assertThat(svc.calculatePriceCents(session, List.of(highOccupancy, weekend))).isEqualTo(11000L);

        // Fixed override wins when priority is higher
        PricingRuleEntity fixed = new PricingRuleEntity();
        fixed.setRuleType("FIXED_OVERRIDE");
        fixed.setSpotId(1L);
        fixed.setFixedPriceCents(8888L);
        fixed.setPriority(1);
        fixed.setActive(true);
        assertThat(svc.calculatePriceCents(session, List.of(fixed, highOccupancy, weekend))).isEqualTo(8888L);
    }
}

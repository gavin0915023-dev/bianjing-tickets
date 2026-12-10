package com.scenic.ticketing.common.money;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Exact integer minor-unit (cents/fen) monetary utilities.
 * Prohibits float/double arithmetic everywhere in ticketing financial flows.
 */
public final class MoneyUtils {

    private MoneyUtils() {}

    public static long multiplyExact(long unitPriceCents, int quantity) {
        if (unitPriceCents < 0 || quantity <= 0) {
            throw new IllegalArgumentException("Invalid price or quantity");
        }
        return Math.multiplyExact(unitPriceCents, (long) quantity);
    }

    /**
     * Applies basis-point multiplier (10000 = 1.00x) with exact HALF_UP integer rounding.
     */
    public static long applyBasisPoints(long baseCents, int multiplierBps) {
        if (baseCents < 0 || multiplierBps < 0) {
            throw new IllegalArgumentException("Negative base or multiplier");
        }
        long product = Math.multiplyExact(baseCents, (long) multiplierBps);
        return Math.addExact(product, 5000L) / 10000L;
    }

    public static BigDecimal centsToYuan(long cents) {
        return BigDecimal.valueOf(cents, 2).setScale(2, RoundingMode.UNNECESSARY);
    }

    public static String formatYuan(long cents) {
        return centsToYuan(cents).toPlainString();
    }
}

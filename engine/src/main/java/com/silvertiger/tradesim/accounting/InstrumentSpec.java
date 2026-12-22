package com.silvertiger.tradesim.accounting;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The contract terms P&L depends on. Maps onto the {@code instrument} table.
 *
 * <p>The value of one tick is derived as {@code tickSize x contractMultiplier} and must be a whole number
 * of cents. That is what lets the ledger use exact {@code long} arithmetic: a contract that breaks the rule
 * is rejected here rather than rounded somewhere downstream.
 */
public record InstrumentSpec(long id, String symbol, BigDecimal tickSize, BigDecimal contractMultiplier) {

    public InstrumentSpec {
        Objects.requireNonNull(symbol);
        if (tickSize.signum() <= 0) throw new IllegalArgumentException("tickSize must be positive");
        if (contractMultiplier.signum() <= 0) throw new IllegalArgumentException("contractMultiplier must be positive");
        try {
            centsPerTick(tickSize, contractMultiplier);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(symbol + ": one tick is not a whole number of cents ("
                    + tickSize.multiply(contractMultiplier).toPlainString() + ")", e);
        }
    }

    public static InstrumentSpec of(long id, String symbol, String tickSize, String contractMultiplier) {
        return new InstrumentSpec(id, symbol, new BigDecimal(tickSize), new BigDecimal(contractMultiplier));
    }

    /** P&L of a one-tick move on one contract, in cents. */
    public long tickValueCents() {
        return centsPerTick(tickSize, contractMultiplier);
    }

    public BigDecimal toPrice(long ticks) {
        return tickSize.multiply(BigDecimal.valueOf(ticks));
    }

    private static long centsPerTick(BigDecimal tickSize, BigDecimal multiplier) {
        return tickSize.multiply(multiplier).movePointRight(2).longValueExact();
    }
}

package com.silvertiger.tradesim.replay;

/**
 * Converts the legacy {@code double} prices in {@code com.quantrse.orderbook.Message} into integer ticks.
 * Rejects off-tick prices instead of silently rounding them, because a rounding error here would put a
 * real order on the wrong level and corrupt every queue position at that level.
 */
public record PriceScale(double tickSize) {
    private static final double EPSILON = 1e-6;

    public PriceScale {
        if (!(tickSize > 0)) throw new IllegalArgumentException("tickSize must be positive");
    }

    public long toTicks(double price) {
        double raw = price / tickSize;
        long ticks = Math.round(raw);
        if (Math.abs(raw - ticks) > EPSILON) {
            throw new IllegalArgumentException("price " + price + " is not on the " + tickSize + " tick grid");
        }
        return ticks;
    }

    public double toPrice(long ticks) {
        return ticks * tickSize;
    }
}

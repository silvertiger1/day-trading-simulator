package com.silvertiger.tradesim.matching;

/**
 * One-way delay from the user's action to the exchange's matching engine.
 * Implementations must be deterministic for a given construction (e.g. seeded), so a
 * replayed session reproduces the same fills.
 */
public interface LatencyModel {

    /** Delay from submit to the order becoming live at the exchange. */
    long entryDelayNanos(SimOrder order);

    /** Delay from a cancel request to the cancel taking effect at the exchange. */
    long cancelDelayNanos(SimOrder order);

    LatencyModel ZERO = new FixedLatency(0, 0);
}

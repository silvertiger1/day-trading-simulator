package com.silvertiger.tradesim.matching;

import java.util.SplittableRandom;

/**
 * Base delay plus uniform jitter in [0, jitterNanos]. Seeded, so the same seed and the same
 * sequence of calls yield the same delays (persist the seed with the session).
 */
public final class JitteredLatency implements LatencyModel {
    private final long baseEntryNanos;
    private final long baseCancelNanos;
    private final long jitterNanos;
    private final SplittableRandom rng;

    public JitteredLatency(long baseEntryNanos, long baseCancelNanos, long jitterNanos, long seed) {
        if (baseEntryNanos < 0 || baseCancelNanos < 0 || jitterNanos < 0) {
            throw new IllegalArgumentException("latency must be >= 0");
        }
        this.baseEntryNanos = baseEntryNanos;
        this.baseCancelNanos = baseCancelNanos;
        this.jitterNanos = jitterNanos;
        this.rng = new SplittableRandom(seed);
    }

    private long jitter() {
        return jitterNanos == 0 ? 0 : rng.nextLong(jitterNanos + 1);
    }

    @Override public long entryDelayNanos(SimOrder order) { return baseEntryNanos + jitter(); }

    @Override public long cancelDelayNanos(SimOrder order) { return baseCancelNanos + jitter(); }
}

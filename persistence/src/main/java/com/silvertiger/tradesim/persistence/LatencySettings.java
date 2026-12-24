package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.matching.JitteredLatency;
import com.silvertiger.tradesim.matching.LatencyModel;

/** A latency model that can be saved and rebuilt exactly. The same seed always gives the same delays. */
public record LatencySettings(long entryNanos, long cancelNanos, long jitterNanos, long seed) {
    public static final LatencySettings NONE = new LatencySettings(0, 0, 0, 0);

    LatencyModel toModel() {
        return new JitteredLatency(entryNanos, cancelNanos, jitterNanos, seed);
    }
}

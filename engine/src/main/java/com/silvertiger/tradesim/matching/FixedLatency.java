package com.silvertiger.tradesim.matching;

public record FixedLatency(long entryNanos, long cancelNanos) implements LatencyModel {
    public FixedLatency {
        if (entryNanos < 0 || cancelNanos < 0) throw new IllegalArgumentException("latency must be >= 0");
    }

    @Override public long entryDelayNanos(SimOrder order) { return entryNanos; }

    @Override public long cancelDelayNanos(SimOrder order) { return cancelNanos; }
}

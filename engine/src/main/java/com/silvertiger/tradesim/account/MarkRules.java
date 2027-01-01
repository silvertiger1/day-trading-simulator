package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.InstrumentSpec;

/**
 * When to trust the middle of the market. Set per instrument, because a gap that is normal in one is alarming in another.
 *
 * @param maxSpreadTicks a wider gap than this between best bid and best offer isn't trusted
 * @param holdNanos      how long the last good price stands in, in market time, before the closing price is used
 */
public record MarkRules(long maxSpreadTicks, long holdNanos) {

    private static final long THREE_SECONDS = 3_000_000_000L;

    public MarkRules {
        if (maxSpreadTicks < 1) throw new IllegalArgumentException("the widest normal spread must be at least one tick");
        if (holdNanos < 0) throw new IllegalArgumentException("hold time must be >= 0");
    }

    /** Starting points, not measurements. The market-data tool's "spreads" command shows how they fit real data. */
    public static MarkRules defaultFor(InstrumentSpec instrument) {
        return new MarkRules(switch (instrument.symbol()) {
            case "NQ" -> 20;
            case "GC" -> 10;
            case "CL" -> 5;
            default -> 4;
        }, THREE_SECONDS);
    }
}

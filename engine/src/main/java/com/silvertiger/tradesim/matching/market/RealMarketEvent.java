package com.silvertiger.tradesim.matching.market;

import com.silvertiger.tradesim.matching.Side;

/**
 * Normalized order-level (L3) market event, the engine's view of one replayed
 * {@code market_data_event} row. A thin adapter maps Databento MBO actions onto these.
 *
 * <p><b>Adapter contract:</b> within one exchange packet (same ts), a {@link Trade} must be
 * delivered <i>before</i> the book deltas it caused. Queue tracking relies on this so trade
 * volume consumes the queue ahead exactly once.
 */
public sealed interface RealMarketEvent {
    long tsNanos();

    record Add(long tsNanos, long orderId, Side side, long priceTicks, long qty) implements RealMarketEvent {}

    /** New price and/or size. Price change or size increase loses time priority; size decrease keeps it. */
    record Modify(long tsNanos, long orderId, long priceTicks, long qty) implements RealMarketEvent {}

    /** Order left the book (cancelled, or fully filled). */
    record Delete(long tsNanos, long orderId) implements RealMarketEvent {}

    /** Trade print. {@code aggressor} is null when the feed doesn't attribute a side. Does not mutate the book. */
    record Trade(long tsNanos, Side aggressor, long priceTicks, long qty) implements RealMarketEvent {}

    /** Book reset (e.g. start-of-day snapshot or feed recovery). */
    record Clear(long tsNanos) implements RealMarketEvent {}
}

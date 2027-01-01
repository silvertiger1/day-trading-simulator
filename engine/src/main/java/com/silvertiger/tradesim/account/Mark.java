package com.silvertiger.tradesim.account;

/**
 * The price a position is valued at, and where it came from.
 *
 * @param halfTicks twice the price in ticks, because the middle of a one-tick spread falls between two prices
 */
public record Mark(long halfTicks, Basis basis) {

    public enum Basis {
        /** Halfway between best bid and best offer. */
        MID,
        /** The spread has just become too wide to trust, so this is the last good middle price. */
        HELD,
        /** It has stayed wide: the best bid for a long position, the best offer for a short one. */
        CLOSING_PRICE,
        /** Nobody is there to close against. The last price there was, for want of anything better. */
        NO_PRICE
    }

    public double ticks() { return halfTicks / 2.0; }
}

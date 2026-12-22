package com.silvertiger.tradesim.matching;

public enum Side {
    BUY, SELL;

    public Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    /** Would an order on this side priced at {@code myPrice} trade against contra liquidity at {@code contraPrice}? */
    public boolean canTradeAt(long myPrice, long contraPrice) {
        return this == BUY ? myPrice >= contraPrice : myPrice <= contraPrice;
    }

    /**
     * Compares two contra-side prices from this side's point of view as an aggressor.
     * Positive if {@code a} is further into the book (worse for this aggressor) than {@code b}.
     */
    int compareDepth(long a, long b) {
        return this == BUY ? Long.compare(a, b) : Long.compare(b, a);
    }
}

package com.silvertiger.tradesim.accounting;

/**
 * Rollup of an account's open lots in one instrument. Maps onto {@code portfolio_position}. Derived, never the
 * source of truth: {@code qty} is the signed sum of open lots, {@code realizedPnlCents} the sum of lot consumptions.
 *
 * @param qty signed contracts: positive long, negative short, 0 flat
 */
public record PortfolioPosition(long accountId, long instrumentId, long qty, long realizedPnlCents) {
    public boolean isFlat() { return qty == 0; }
}

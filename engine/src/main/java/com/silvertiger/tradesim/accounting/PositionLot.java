package com.silvertiger.tradesim.accounting;

/**
 * Immutable view of one tax lot: the contracts one opening fill added to a position. Maps onto {@code position_lot}.
 * {@code qtyRemaining} is as of the moment the view was taken; 0 means closed.
 */
public record PositionLot(
        long id,
        long accountId,
        long instrumentId,
        PositionSide side,
        long qtyOpened,
        long qtyRemaining,
        long entryPriceTicks,
        long entryTs,
        long originatingFillId) {
}

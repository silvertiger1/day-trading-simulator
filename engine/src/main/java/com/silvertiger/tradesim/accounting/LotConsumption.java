package com.silvertiger.tradesim.accounting;

/**
 * One lot closed (fully or partly) by one fill, and the P&L that realised. Maps onto {@code fill_lot_consumption}.
 * Entry and exit prices are carried so a row can be audited without joining back to the lot and the fill.
 */
public record LotConsumption(
        long id,
        long fillId,
        long lotId,
        long qtyConsumed,
        long entryPriceTicks,
        long exitPriceTicks,
        long realizedPnlCents) {
}

package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.InstrumentSpec;

/**
 * Equity fell below maintenance margin, so the broker is closing some or all of this position with a market order.
 *
 * @param positionQty signed contracts held just before
 * @param closeQty    how many of them are being closed
 * @param mark        the price that the position was valued at
 */
public record MarginCall(
        long tsNanos,
        InstrumentSpec instrument,
        long positionQty,
        long closeQty,
        Mark mark,
        long equityCents,
        long maintenanceMarginCents,
        long liquidationOrderId) {
}

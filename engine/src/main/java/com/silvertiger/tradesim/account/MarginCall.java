package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.InstrumentSpec;

/** Equity fell below maintenance margin, so the broker is closing this position with a market order. */
public record MarginCall(
        long tsNanos,
        InstrumentSpec instrument,
        long positionQty,
        long equityCents,
        long maintenanceMarginCents,
        long liquidationOrderId) {
}

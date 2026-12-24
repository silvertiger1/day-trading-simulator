package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

/** A market event and the instrument it belongs to. A data set is a list of these in replay order. */
public record MarketEvent(InstrumentSpec instrument, RealMarketEvent event) {
}

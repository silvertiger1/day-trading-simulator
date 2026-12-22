package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.SimFill;

import java.util.List;
import java.util.Optional;

/**
 * Everything one fill did to the books: the unit slice 3 reads for margin and slice 4 writes in one transaction.
 *
 * @param consumptions lots this fill closed, oldest first; empty if it only opened
 * @param openedLot    the lot it opened, or null if it only closed. Both are present on a reversal.
 * @param position     the position immediately after this fill
 */
public record BookedFill(
        long fillId,
        InstrumentSpec instrument,
        SimFill fill,
        List<LotConsumption> consumptions,
        PositionLot openedLot,
        PortfolioPosition position) {

    public BookedFill {
        consumptions = List.copyOf(consumptions);
    }

    public long realizedPnlCents() {
        return consumptions.stream().mapToLong(LotConsumption::realizedPnlCents).sum();
    }

    public Optional<PositionLot> opened() {
        return Optional.ofNullable(openedLot);
    }

    public boolean isReversal() {
        return openedLot != null && !consumptions.isEmpty();
    }
}

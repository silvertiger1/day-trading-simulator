package com.silvertiger.tradesim.matching.market;

import com.silvertiger.tradesim.matching.Side;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Optional;

/** Read-only view of the reconstructed real (historical) order book. */
public interface BookView {
    /** Levels on {@code side}, best price first, lazily. */
    Iterator<PriceLevel> levelsFromBest(Side side);

    /** The best price on {@code side}, or null if nobody is there. */
    default Long bestPrice(Side side) {
        Iterator<PriceLevel> it = levelsFromBest(side);
        return it.hasNext() ? it.next().priceTicks() : null;
    }

    long sizeAt(Side side, long priceTicks);

    /** Real orders resting at a level in time priority: orderId -> remaining qty (a copy). */
    LinkedHashMap<Long, Long> queueAt(Side side, long priceTicks);

    Optional<RealOrderView> order(long orderId);
}

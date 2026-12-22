package com.silvertiger.tradesim.matching;

import java.util.List;
import java.util.OptionalLong;

/**
 * Cancel-newest self-trade prevention. Finds the account's own resting order that an incoming
 * order would reach first; the engine lets the incoming order trade real liquidity up to that
 * point (including real size queued ahead of the own order at its price), then cancels the
 * incoming remainder. The resting order is never touched.
 */
final class SelfTradePreventionPolicy {

    /** The closest own resting order on the contra side. {@code aheadQty} = real size that trades before it. */
    record Block(long priceTicks, long aheadQty) {}

    Block findBlock(SimOrder incoming, List<PriceLevelQueueTracker.QueuePosition> resting) {
        Side contra = incoming.side().opposite();
        OptionalLong best = OptionalLong.empty();
        long minAhead = Long.MAX_VALUE;
        for (PriceLevelQueueTracker.QueuePosition p : resting) {
            SimOrder o = p.order;
            if (o.accountId() != incoming.accountId() || o.side() != contra || o.id() == incoming.id()) continue;
            if (best.isEmpty() || incoming.side().compareDepth(p.price, best.getAsLong()) < 0) {
                best = OptionalLong.of(p.price);
                minAhead = p.realAheadQty();
            } else if (p.price == best.getAsLong()) {
                minAhead = Math.min(minAhead, p.realAheadQty());
            }
        }
        return best.isEmpty() ? null : new Block(best.getAsLong(), minAhead);
    }
}

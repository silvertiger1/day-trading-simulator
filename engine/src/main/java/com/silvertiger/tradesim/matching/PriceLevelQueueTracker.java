package com.silvertiger.tradesim.matching;

import com.silvertiger.tradesim.matching.market.BookView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tracks each resting simulated order's position in its price-level queue.
 *
 * <p>Two kinds of size can sit ahead of a simulated order:
 * <ul>
 *   <li><b>Real ahead</b>: the exact real order ids resting at the level when it joined (MBO makes this
 *       exact). Later joiners are behind and never counted. Tracked sizes only ever decrease, so trade
 *       consumption followed by the real book delta never double-counts.</li>
 *   <li><b>Simulated ahead</b>: earlier-resting simulated orders at the same side and price. Derived
 *       live from their remaining qty (never snapshotted), so it shrinks automatically when they fill
 *       or cancel.</li>
 * </ul>
 * Fills follow virtual FIFO across both; real-ahead state follows the real book.
 */
final class PriceLevelQueueTracker {

    static final class QueuePosition {
        final SimOrder order;
        final long price;
        final long restSeq;
        /** Real orderId -> qty still ahead of us, in time priority. */
        final LinkedHashMap<Long, Long> ahead;

        QueuePosition(SimOrder order, long price, long restSeq, LinkedHashMap<Long, Long> ahead) {
            this.order = order;
            this.price = price;
            this.restSeq = restSeq;
            this.ahead = ahead;
        }

        long realAheadQty() {
            long sum = 0;
            for (long q : ahead.values()) sum += q;
            return sum;
        }
    }

    /** Point-in-time breakdown of what sits ahead of one resting order. */
    record QueueSnapshot(long realAhead, long simAhead) {
        long total() { return realAhead + simAhead; }
    }

    // Insertion order == restSeq order, which gives deterministic iteration.
    private final Map<Long, QueuePosition> bySimOrderId = new LinkedHashMap<>();
    private long nextRestSeq;

    QueuePosition join(SimOrder order, long price, BookView book) {
        QueuePosition p = new QueuePosition(order, price, nextRestSeq++, book.queueAt(order.side(), price));
        bySimOrderId.put(order.id(), p);
        return p;
    }

    void leave(long simOrderId) {
        bySimOrderId.remove(simOrderId);
    }

    Optional<QueuePosition> get(long simOrderId) {
        return Optional.ofNullable(bySimOrderId.get(simOrderId));
    }

    /** Snapshot copy in rest order, safe to iterate while fills remove positions. */
    List<QueuePosition> positions() {
        return new ArrayList<>(bySimOrderId.values());
    }

    /**
     * Resting positions on {@code side}, best price first (highest bid / lowest ask), then rest order.
     * This is the order in which an arriving contra order would reach them.
     */
    List<QueuePosition> positionsByPriority(Side side) {
        Comparator<QueuePosition> byPrice = Comparator.comparingLong(p -> p.price);
        if (side == Side.BUY) byPrice = byPrice.reversed();
        return bySimOrderId.values().stream()
                .filter(p -> p.order.side() == side)
                .sorted(byPrice.thenComparingLong(p -> p.restSeq))
                .toList();
    }

    /** Remaining qty of live simulated orders queued ahead of {@code p} at the same side and price. */
    long simAheadQty(QueuePosition p) {
        long sum = 0;
        for (QueuePosition q : bySimOrderId.values()) {
            if (q.restSeq < p.restSeq && q.price == p.price && q.order.side() == p.order.side()) {
                sum += q.order.remaining();
            }
        }
        return sum;
    }

    QueueSnapshot snapshot(QueuePosition p) {
        return new QueueSnapshot(p.realAheadQty(), simAheadQty(p));
    }

    /** Real order modified. Losing priority means it re-joined behind us; otherwise its size can only shrink. */
    void onRealModify(long realOrderId, long newQty, boolean losesPriority) {
        for (QueuePosition p : bySimOrderId.values()) {
            Long tracked = p.ahead.get(realOrderId);
            if (tracked == null) continue;
            if (losesPriority || newQty <= 0) p.ahead.remove(realOrderId);
            else p.ahead.put(realOrderId, Math.min(tracked, newQty));
        }
    }

    void onRealDelete(long realOrderId) {
        for (QueuePosition p : bySimOrderId.values()) p.ahead.remove(realOrderId);
    }

    /** Trade volume at our price eats the real front of the queue first. Returns how much real size absorbed it. */
    long consumeRealAhead(QueuePosition p, long tradeQty) {
        long left = tradeQty;
        Iterator<Map.Entry<Long, Long>> it = p.ahead.entrySet().iterator();
        while (left > 0 && it.hasNext()) {
            Map.Entry<Long, Long> e = it.next();
            long take = Math.min(left, e.getValue());
            left -= take;
            if (take == e.getValue()) it.remove();
            else e.setValue(e.getValue() - take);
        }
        return tradeQty - left;
    }
}

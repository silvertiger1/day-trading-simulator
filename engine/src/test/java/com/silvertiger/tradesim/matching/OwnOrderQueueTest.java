package com.silvertiger.tradesim.matching;

import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Limitation 1: several of the user's own resting orders at the same price. */
class OwnOrderQueueTest {

    static final long ACCT = 1;

    final List<SimFill> fills = new ArrayList<>();
    MatchingEngine engine;
    long realId;

    @BeforeEach
    void setUp() {
        fills.clear();
        engine = new MatchingEngine(new L3Book(), new MatchingListener() {
            public void onFill(SimFill f) { fills.add(f); }
            public void onOrderUpdated(SimOrder o) { }
        });
        realId = 1000;
    }

    long add(long ts, Side side, long price, long qty) {
        long id = ++realId;
        engine.onMarketEvent(new Add(ts, id, side, price, qty));
        return id;
    }

    long filled(long orderId) {
        return fills.stream().filter(f -> f.orderId() == orderId).mapToLong(SimFill::qty).sum();
    }

    @Test
    void secondOrderCountsFirstOrderAsAhead() {
        add(1, BUY, 100, 4);                                   // real a
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2); // sim1
        add(3, BUY, 100, 6);                                   // real b (behind sim1)
        engine.submit(SimOrder.limit(2, ACCT, BUY, 5, 100), 4); // sim2

        assertEquals(4L, engine.queueAheadQty(1).orElseThrow());
        assertEquals(15L, engine.queueAheadQty(2).orElseThrow()); // a 4 + sim1 5 + b 6
        long[] breakdown = engine.queueAheadBreakdown(2).orElseThrow();
        assertEquals(10, breakdown[0]);
        assertEquals(5, breakdown[1]);
    }

    @Test
    void printIsAllocatedInVirtualFifoAcrossOwnOrders() {
        // Queue at 100: [a=4, sim1=5, b=6, sim2=5]
        add(1, BUY, 100, 4);
        SimOrder sim1 = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(sim1, 2);
        add(3, BUY, 100, 6);
        SimOrder sim2 = SimOrder.limit(2, ACCT, BUY, 5, 100);
        engine.submit(sim2, 4);

        engine.onMarketEvent(new Trade(5, SELL, 100, 17)); // a4 + sim1 5 + b6 = 15, so sim2 gets 2
        assertEquals(5, filled(1));
        assertEquals(2, filled(2));
    }

    @Test
    void partiallyFilledEarlierOrderBlocksLaterOne() {
        add(1, BUY, 100, 4);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2);
        engine.submit(SimOrder.limit(2, ACCT, BUY, 5, 100), 3);

        engine.onMarketEvent(new Trade(4, SELL, 100, 7)); // a4, then sim1 gets 3 of 5
        assertEquals(3, filled(1));
        assertEquals(0, filled(2));
        assertEquals(2L, engine.queueAheadQty(2).orElseThrow()); // just sim1's remaining 2
    }

    @Test
    void earlierOwnOrderCancelMovesLaterOneUp() {
        add(1, BUY, 100, 4);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2);
        engine.submit(SimOrder.limit(2, ACCT, BUY, 5, 100), 3);
        assertEquals(9L, engine.queueAheadQty(2).orElseThrow());

        engine.cancel(1, 4);
        assertEquals(4L, engine.queueAheadQty(2).orElseThrow());
        engine.onMarketEvent(new Trade(5, SELL, 100, 6));
        assertEquals(2, filled(2));
    }

    @Test
    void realDeltaAfterPrintDoesNotResurrectConsumedSize() {
        long a = add(1, BUY, 100, 4);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2);
        engine.submit(SimOrder.limit(2, ACCT, BUY, 5, 100), 3);
        engine.onMarketEvent(new Trade(4, SELL, 100, 4)); // consumes a exactly
        engine.onMarketEvent(new Delete(4, a));
        assertEquals(0L, engine.queueAheadQty(1).orElseThrow());
        assertEquals(5L, engine.queueAheadQty(2).orElseThrow());
    }

    @Test
    void crossingArrivalSweepsBestPriceThenRestOrder() {
        add(1, BUY, 98, 10);
        add(1, SELL, 103, 10);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 3, 100), 2); // rests first, lower price
        engine.submit(SimOrder.limit(2, ACCT, BUY, 3, 101), 3); // better price
        engine.submit(SimOrder.limit(3, ACCT, BUY, 3, 101), 4); // same price, later

        add(5, SELL, 100, 7); // sweeps 101 (order 2, then 3), then 100 (order 1)
        assertEquals(3, filled(2));
        assertEquals(3, filled(3));
        assertEquals(1, filled(1));
        assertEquals(101, fills.get(0).priceTicks());
        assertEquals(2, fills.get(0).orderId());
    }

    @Test
    void tradeThroughFillsAllOwnOrdersAtThatLevel() {
        add(1, BUY, 100, 4);
        add(1, BUY, 99, 20);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2);
        engine.submit(SimOrder.limit(2, ACCT, BUY, 5, 100), 3);
        engine.onMarketEvent(new Trade(4, SELL, 99, 1));
        assertEquals(5, filled(1));
        assertEquals(5, filled(2));
    }
}

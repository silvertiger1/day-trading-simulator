package com.silvertiger.tradesim.matching;

import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Limitation 2: order-entry and cancel latency. Timestamps are nanoseconds. */
class LatencyModelTest {

    static final long ACCT = 1;

    static final class Recorder implements MatchingListener {
        final List<SimFill> fills = new ArrayList<>();
        final List<String> cancelRejects = new ArrayList<>();
        public void onFill(SimFill f) { fills.add(f); }
        public void onOrderUpdated(SimOrder o) { }
        public void onCancelRejected(SimOrder o, String reason) { cancelRejects.add(reason); }
    }

    Recorder rec = new Recorder();

    MatchingEngine engine(LatencyModel latency) {
        rec = new Recorder();
        return new MatchingEngine(new L3Book(), rec, latency);
    }

    @Test
    void orderIsPendingNewUntilItArrives() {
        MatchingEngine e = engine(new FixedLatency(1_000, 0));
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        e.submit(o, 10_000);
        assertEquals(OrderStatus.PENDING_NEW, o.status());
        assertTrue(o.arrivedTs() == null);

        e.onMarketEvent(new Trade(11_000, BUY, 105, 1)); // at the due time: not yet
        assertEquals(OrderStatus.PENDING_NEW, o.status());
        e.onMarketEvent(new Trade(11_001, BUY, 105, 1)); // after it
        assertEquals(OrderStatus.WORKING, o.status());
        assertEquals(11_000L, o.arrivedTs());
    }

    @Test
    void marketOrderMeetsTheBookAsOfArrivalNotSubmission() {
        MatchingEngine e = engine(new FixedLatency(1_000, 0));
        e.onMarketEvent(new Add(1, 1, SELL, 101, 5));
        e.onMarketEvent(new Add(1, 2, SELL, 102, 5));
        SimOrder o = SimOrder.market(1, ACCT, BUY, 5);
        e.submit(o, 10_000);

        e.onMarketEvent(new Delete(10_500, 1)); // best offer vanishes while we're in flight
        e.onMarketEvent(new Trade(12_000, BUY, 102, 1));

        assertEquals(OrderStatus.FILLED, o.status());
        assertEquals(102, rec.fills.get(0).priceTicks()); // paid up: slippage from latency
        assertEquals(11_000, rec.fills.get(0).tsNanos());
    }

    @Test
    void queuePositionIsSnapshottedAtArrival() {
        MatchingEngine e = engine(new FixedLatency(1_000, 0));
        e.onMarketEvent(new Add(1, 1, BUY, 100, 4));
        e.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 10_000);
        e.onMarketEvent(new Add(10_200, 2, BUY, 100, 6)); // someone faster joins first
        e.drainScheduled();
        assertEquals(10L, e.queueAheadQty(1).orElseThrow());
    }

    @Test
    void cancelArrivingAfterFillIsRejected() {
        MatchingEngine e = engine(new FixedLatency(0, 2_000));
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        e.submit(o, 10_000);
        assertTrue(e.cancel(1, 11_000));   // sent, lands at 13_000
        assertTrue(o.cancelPending());
        assertFalse(e.cancel(1, 11_500));  // one cancel in flight at a time

        e.onMarketEvent(new Trade(12_000, SELL, 99, 1)); // trades through before cancel lands
        e.drainScheduled();

        assertEquals(OrderStatus.FILLED, o.status());
        assertEquals(1, rec.cancelRejects.size());
        assertTrue(rec.cancelRejects.get(0).startsWith("too late to cancel"));
    }

    @Test
    void cancelLandingInTimeCancels() {
        MatchingEngine e = engine(new FixedLatency(0, 2_000));
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        e.submit(o, 10_000);
        e.cancel(1, 11_000);
        e.onMarketEvent(new Trade(14_000, SELL, 99, 1)); // would have filled, but cancel landed at 13_000
        assertEquals(OrderStatus.CANCELED, o.status());
        assertEquals(0, rec.fills.size());
    }

    @Test
    void cancelCannotOvertakeItsOrder() {
        MatchingEngine e = engine(new FixedLatency(5_000, 100));
        e.onMarketEvent(new Add(1, 1, SELL, 101, 5));
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 101); // marketable on arrival
        e.submit(o, 10_000);   // arrives 15_000
        e.cancel(1, 10_100);   // would land 10_200, but is held until 15_000, behind the order
        e.drainScheduled();
        assertEquals(OrderStatus.FILLED, o.status());
        assertEquals(1, rec.cancelRejects.size());
    }

    @Test
    void stopTriggersWithoutExtraEntryLatency() {
        MatchingEngine e = engine(new FixedLatency(1_000, 0));
        e.onMarketEvent(new Add(1, 1, BUY, 98, 10));
        SimOrder stop = SimOrder.stop(1, ACCT, SELL, 5, 99);
        e.submit(stop, 10);                                // live at 1_010
        e.onMarketEvent(new Trade(2_000, SELL, 99, 1));
        e.onMarketEvent(new Trade(2_001, BUY, 105, 1));
        assertEquals(OrderStatus.FILLED, stop.status());
        assertEquals(2_000, rec.fills.get(0).tsNanos());
    }

    @Test
    void jitterIsDeterministicPerSeed() {
        SimOrder probe = SimOrder.market(1, ACCT, BUY, 1);
        JitteredLatency a = new JitteredLatency(1_000, 500, 300, 42L);
        JitteredLatency b = new JitteredLatency(1_000, 500, 300, 42L);
        for (int i = 0; i < 100; i++) {
            long da = a.entryDelayNanos(probe);
            assertEquals(da, b.entryDelayNanos(probe));
            assertTrue(da >= 1_000 && da <= 1_300);
        }
    }
}

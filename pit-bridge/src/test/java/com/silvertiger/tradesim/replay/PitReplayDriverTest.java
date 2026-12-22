package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.LookaheadViolationException;
import com.quantrse.orderbook.Message;
import com.quantrse.orderbook.MessageType;
import com.quantrse.orderbook.OrderBookAggregator;
import com.quantrse.orderbook.SequenceGapHandler;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.MatchingListener;
import com.silvertiger.tradesim.matching.OrderStatus;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PitReplayDriverTest {

    final List<SimFill> fills = new ArrayList<>();
    final L3Book book = new L3Book();
    final MatchingEngine engine = new MatchingEngine(book, new MatchingListener() {
        public void onFill(SimFill f) { fills.add(f); }
        public void onOrderUpdated(SimOrder o) { }
    });
    final OrderBookAggregator features = new OrderBookAggregator();
    final PitReplayDriver driver = new PitReplayDriver(
            new SequenceGapHandler(0L, 64),
            new PitMessageAdapter(new PriceScale(0.01), PitMessageAdapter.SystemMessagePolicy.IGNORE),
            book, engine, features);

    static Message msg(long seq, MessageType t, long id, char side, double px, long qty) {
        return new Message(seq, 1_000 + seq * 10, t, id, side, px, qty);
    }

    @Test
    void outOfOrderPacketsAreReorderedBeforeMatching() {
        driver.onRawMessage(msg(0, MessageType.ADD, 1, 'B', 100.00, 4));
        engine.submit(SimOrder.limit(1, 1, Side.BUY, 5, 10_000), 1_005);

        // seq 2 arrives before seq 1 on the wire
        driver.onRawMessage(msg(2, MessageType.EXECUTE, 2, 'B', 100.00, 3));
        assertEquals(0, fills.size());                        // held by the gap handler
        driver.onRawMessage(msg(1, MessageType.ADD, 2, 'B', 100.00, 6)); // joins behind our order
        // seq1 then seq2 applied: order 2 is behind us, so its execution means we were hit first
        driver.onRawMessage(msg(3, MessageType.EXECUTE, 1, 'B', 100.00, 4));
        driver.finish();

        assertEquals(1, fills.size());
        assertEquals(3, fills.get(0).qty());
        assertEquals(OrderStatus.PARTIALLY_FILLED, engine.liveOrder(1).orElseThrow().status());
        assertEquals(100.00, features.snapshot(0).bestBid(), 1e-9); // L2 features still fed
    }

    @Test
    void horizonGuardrailStillApplies() {
        driver.setHorizon(1_000);
        driver.onRawMessage(msg(0, MessageType.ADD, 1, 'B', 100.00, 4));
        assertThrows(LookaheadViolationException.class,
                () -> driver.onRawMessage(msg(1, MessageType.ADD, 2, 'B', 100.00, 4)));
    }
}

package com.silvertiger.tradesim.matching;

import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Clear;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Modify;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchingEngineTest {

    static final long ACCT = 1, OTHER_ACCT = 2;

    static final class Recorder implements MatchingListener {
        final List<SimFill> fills = new ArrayList<>();
        public void onFill(SimFill f) { fills.add(f); }
        public void onOrderUpdated(SimOrder o) { }
        long filledQty(long orderId) { return fills.stream().filter(f -> f.orderId() == orderId).mapToLong(SimFill::qty).sum(); }
    }

    Recorder rec;
    MatchingEngine engine;
    long realId;

    @BeforeEach
    void setUp() {
        rec = new Recorder();
        engine = new MatchingEngine(new L3Book(), rec);
        realId = 1000;
    }

    long add(long ts, Side side, long price, long qty) {
        long id = ++realId;
        engine.onMarketEvent(new Add(ts, id, side, price, qty));
        return id;
    }

    // --- Taker behaviour ----------------------------------------------------------------

    @Test
    void marketOrderWalksLevelsBestFirst() {
        add(1, SELL, 101, 5);
        add(1, SELL, 102, 10);
        SimOrder o = SimOrder.market(1, ACCT, BUY, 8);
        engine.submit(o, 2);

        assertEquals(2, rec.fills.size());
        assertEquals(101, rec.fills.get(0).priceTicks());
        assertEquals(5, rec.fills.get(0).qty());
        assertEquals(102, rec.fills.get(1).priceTicks());
        assertEquals(3, rec.fills.get(1).qty());
        assertEquals(Liquidity.TAKER, rec.fills.get(0).liquidity());
        assertEquals(OrderStatus.FILLED, o.status());
    }

    @Test
    void marketOrderRemainderCanceledWhenBookExhausted() {
        add(1, SELL, 101, 3);
        SimOrder o = SimOrder.market(1, ACCT, BUY, 10);
        engine.submit(o, 2);
        assertEquals(3, o.filledQty());
        assertEquals(OrderStatus.CANCELED, o.status());
    }

    @Test
    void marketableLimitTakesUpToLimitThenRestsRemainder() {
        add(1, SELL, 101, 5);
        add(1, SELL, 102, 5);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 8, 101);
        engine.submit(o, 2);
        assertEquals(5, o.filledQty());
        assertEquals(OrderStatus.PARTIALLY_FILLED, o.status());
        assertEquals(0L, engine.queueAheadQty(1).orElseThrow());
    }

    @Test
    void iocCancelsUnfilledRemainder() {
        add(1, SELL, 101, 4);
        add(1, SELL, 103, 50);
        SimOrder o = SimOrder.ioc(1, ACCT, BUY, 10, 102);
        engine.submit(o, 2);
        assertEquals(4, o.filledQty());
        assertEquals(OrderStatus.CANCELED, o.status());
        assertTrue(engine.liveOrder(1).isEmpty());
    }

    @Test
    void fokIsAllOrNothing() {
        add(1, SELL, 101, 4);
        add(1, SELL, 102, 4);
        SimOrder tooBig = SimOrder.fok(1, ACCT, BUY, 9, 102);
        engine.submit(tooBig, 2);
        assertEquals(0, tooBig.filledQty());
        assertEquals(OrderStatus.CANCELED, tooBig.status());

        SimOrder fits = SimOrder.fok(2, ACCT, BUY, 8, 102);
        engine.submit(fits, 3);
        assertEquals(OrderStatus.FILLED, fits.status());
    }

    @Test
    void sameInstantTakersDoNotDoubleConsumeLiquidity() {
        add(1, SELL, 101, 5);
        SimOrder a = SimOrder.market(1, ACCT, BUY, 4);
        SimOrder b = SimOrder.market(2, OTHER_ACCT, BUY, 4);
        engine.submit(a, 2);
        engine.submit(b, 2);
        assertEquals(4, a.filledQty());
        assertEquals(1, b.filledQty());
    }

    // --- Queue position -----------------------------------------------------------------

    @Test
    void restingLimitFillsOnlyAfterQueueAheadIsConsumed() {
        long r1 = add(1, BUY, 100, 4);
        long r2 = add(1, BUY, 100, 6);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 2);
        assertEquals(10L, engine.queueAheadQty(1).orElseThrow());

        // Trade of 7 eats r1 (4) and 3 of r2; then the book deltas for the same trade arrive.
        engine.onMarketEvent(new Trade(3, SELL, 100, 7));
        engine.onMarketEvent(new Delete(3, r1));
        engine.onMarketEvent(new Modify(3, r2, 100, 3));
        assertEquals(0, o.filledQty());
        assertEquals(3L, engine.queueAheadQty(1).orElseThrow()); // not double-counted

        engine.onMarketEvent(new Trade(4, SELL, 100, 5));
        assertEquals(2, o.filledQty());
        assertEquals(Liquidity.MAKER, rec.fills.get(0).liquidity());
        assertEquals(100, rec.fills.get(0).priceTicks());
    }

    @Test
    void realCancelsAheadAdvanceQueue() {
        add(1, BUY, 100, 4);
        long r2 = add(1, BUY, 100, 6);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 2);
        engine.onMarketEvent(new Delete(3, r2));
        assertEquals(4L, engine.queueAheadQty(1).orElseThrow());
        engine.onMarketEvent(new Trade(4, SELL, 100, 6));
        assertEquals(2, o.filledQty());
    }

    @Test
    void ordersJoiningLaterAreBehindUs() {
        add(1, BUY, 100, 10);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 2);
        add(3, BUY, 100, 50);
        assertEquals(10L, engine.queueAheadQty(1).orElseThrow());
        engine.onMarketEvent(new Trade(4, SELL, 100, 13));
        assertEquals(3, o.filledQty());
    }

    @Test
    void sizeIncreaseLosesPriority() {
        long r1 = add(1, BUY, 100, 4);
        add(1, BUY, 100, 6);
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 2);
        engine.onMarketEvent(new Modify(3, r1, 100, 20));
        assertEquals(6L, engine.queueAheadQty(1).orElseThrow());
    }

    @Test
    void tradeThroughOurPriceFillsFully() {
        add(1, BUY, 100, 10);
        add(1, BUY, 99, 10);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 2);
        engine.onMarketEvent(new Trade(3, SELL, 99, 2));
        assertEquals(OrderStatus.FILLED, o.status());
        assertEquals(100, rec.fills.get(0).priceTicks());
    }

    @Test
    void unattributedTradeDoesNotFill() {
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 1);
        engine.onMarketEvent(new Trade(2, null, 100, 50));
        assertEquals(0, o.filledQty());
    }

    @Test
    void realOrderArrivingAcrossInsideSpreadBidFillsIt() {
        add(1, BUY, 99, 10);
        add(1, SELL, 102, 10);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100); // improves the bid; nothing ahead
        engine.submit(o, 2);
        add(3, SELL, 100, 3);
        assertEquals(3, o.filledQty());
        assertEquals(100, rec.fills.get(0).priceTicks());
    }

    @Test
    void bookClearExpiresRestingOrders() {
        add(1, BUY, 100, 10);
        SimOrder o = SimOrder.limit(1, ACCT, BUY, 5, 100);
        engine.submit(o, 2);
        engine.onMarketEvent(new Clear(3));
        assertEquals(OrderStatus.EXPIRED, o.status());
    }

    // --- Stops --------------------------------------------------------------------------

    @Test
    void stopTriggersOnPrintAndExecutesAfterThePacket() {
        add(1, BUY, 99, 3);
        add(1, BUY, 98, 10);
        SimOrder stop = SimOrder.stop(1, ACCT, SELL, 5, 99);
        engine.submit(stop, 2);

        // Print at 99 consumes the 3 bids at 99; its book delta arrives in the same packet.
        engine.onMarketEvent(new Trade(3, SELL, 99, 3));
        assertEquals(OrderStatus.TRIGGERED, stop.status());
        engine.onMarketEvent(new Delete(3, 1001));
        assertEquals(0, stop.filledQty());

        engine.onMarketEvent(new Trade(4, BUY, 105, 1)); // any later event closes the packet
        assertEquals(OrderStatus.FILLED, stop.status());
        assertEquals(98, rec.fills.get(0).priceTicks());
        assertEquals(3, rec.fills.get(0).tsNanos());
    }

    @Test
    void trailingStopRatchetsOnlyInProtectiveDirection() {
        add(1, BUY, 100, 50);
        engine.onMarketEvent(new Trade(2, BUY, 100, 1));
        SimOrder trail = SimOrder.trailingStop(1, ACCT, SELL, 2, 2);
        engine.submit(trail, 3);
        assertEquals(98L, trail.triggerPrice());

        engine.onMarketEvent(new Trade(4, BUY, 103, 1));
        assertEquals(101L, trail.triggerPrice());
        engine.onMarketEvent(new Trade(5, SELL, 102, 1));
        assertEquals(101L, trail.triggerPrice()); // doesn't loosen
        engine.onMarketEvent(new Trade(6, SELL, 101, 1));
        assertEquals(OrderStatus.TRIGGERED, trail.status());
        engine.drainScheduled();
        assertEquals(OrderStatus.FILLED, trail.status());
    }

    @Test
    void stopLimitRestsWhenNotMarketableAfterTrigger() {
        add(1, SELL, 103, 10);
        SimOrder sl = SimOrder.stopLimit(1, ACCT, BUY, 5, 101, 102);
        engine.submit(sl, 2);
        engine.onMarketEvent(new Trade(3, BUY, 101, 1));
        engine.drainScheduled();
        assertEquals(OrderStatus.WORKING, sl.status());
        assertTrue(engine.queueAheadQty(1).isPresent());
    }

    // --- Self-trade prevention ----------------------------------------------------------

    @Test
    void selfTradePreventionCancelsNewestAndLeavesRestingOrderAlone() {
        add(1, SELL, 101, 3);
        add(1, SELL, 102, 4);
        add(1, SELL, 103, 10);
        SimOrder restingSell = SimOrder.limit(1, ACCT, SELL, 5, 102); // joins behind real 4 @ 102
        engine.submit(restingSell, 2);

        SimOrder buy = SimOrder.market(2, ACCT, BUY, 10);
        engine.submit(buy, 3);

        assertEquals(7, buy.filledQty()); // 3 @ 101 + the 4 real ahead of own order @ 102
        assertEquals(OrderStatus.CANCELED, buy.status());
        assertEquals("self-trade prevention (cancel newest)", buy.statusReason());
        assertEquals(OrderStatus.WORKING, restingSell.status());
        assertEquals(0, restingSell.filledQty());
    }

    @Test
    void selfTradePreventionAppliesEvenWithNoRealLiquidityAtOwnPrice() {
        engine.submit(SimOrder.limit(1, ACCT, SELL, 5, 102), 1);
        SimOrder crossingBuy = SimOrder.limit(2, ACCT, BUY, 5, 102);
        engine.submit(crossingBuy, 2);
        assertEquals(OrderStatus.CANCELED, crossingBuy.status());
    }

    @Test
    void differentAccountsDoNotTriggerStp() {
        add(1, SELL, 101, 10);
        engine.submit(SimOrder.limit(1, OTHER_ACCT, SELL, 5, 101), 2);
        SimOrder buy = SimOrder.market(2, ACCT, BUY, 6);
        engine.submit(buy, 3);
        assertEquals(OrderStatus.FILLED, buy.status());
    }

    // --- Causality ----------------------------------------------------------------------

    @Test
    void rejectsInputsOlderThanTheEngineClock() {
        add(10, SELL, 101, 5);
        assertThrows(CausalityViolationException.class, () -> engine.submit(SimOrder.market(1, ACCT, BUY, 1), 9));
        assertThrows(CausalityViolationException.class, () -> engine.onMarketEvent(new Trade(5, BUY, 101, 1)));
    }

    @Test
    void cancelRemovesRestingOrder() {
        engine.submit(SimOrder.limit(1, ACCT, BUY, 5, 100), 1);
        assertTrue(engine.cancel(1, 2));
        assertFalse(engine.cancel(1, 3));
        assertTrue(engine.queueAheadQty(1).isEmpty());
    }
}

package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.matching.CausalityViolationException;
import com.silvertiger.tradesim.matching.FixedLatency;
import com.silvertiger.tradesim.matching.LatencyModel;
import com.silvertiger.tradesim.matching.OrderStatus;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Clear;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Round made-up margins: $1,000 to open a contract, $800 to keep it. ES is $12.50 a tick, CL $10. */
class AccountServiceTest {

    static final long ACCT = 1;
    static final MarginSpec MARGIN = new MarginSpec(100_000, 80_000);
    static final long FEE = 200;

    final List<MarginCall> calls = new ArrayList<>();
    final List<BookedFill> fills = new ArrayList<>();
    final AccountListener recorder = new AccountListener() {
        @Override public void onMarginCall(MarginCall c) { calls.add(c); }
        @Override public void onFill(BookedFill f, long fee) { fills.add(f); }
    };
    AccountService account;
    TradingSession es, cl;

    void open(long cashDollars, RiskLimits limits, LatencyModel latency) {
        account = new AccountService(ACCT, cashDollars * 100, limits, recorder);
        es = account.openSession(ES, MARGIN, FEE, new L3Book(), latency);
        cl = account.openSession(CL, MARGIN, FEE, new L3Book(), latency);
        // ES 999 bid / 1000 offered, CL 699 / 700, 50 contracts each
        es.onMarketEvent(new Add(1, 1, BUY, 999, 50));
        es.onMarketEvent(new Add(1, 2, SELL, 1000, 50));
        cl.onMarketEvent(new Add(1, 1, BUY, 699, 50));
        cl.onMarketEvent(new Add(1, 2, SELL, 700, 50));
    }

    /** Replaces the whole book with one price each side, 50 contracts each. */
    void quote(TradingSession s, long ts, long bid, long ask) {
        s.onMarketEvent(new Clear(ts));
        s.onMarketEvent(new Add(ts, nextQuote++, BUY, bid, 50));
        s.onMarketEvent(new Add(ts, nextQuote++, SELL, ask, 50));
    }

    long nextQuote = 1_000;

    void open(long cashDollars) { open(cashDollars, RiskLimits.NONE, LatencyModel.ZERO); }

    static SimOrder buy(long id, long qty) { return SimOrder.market(id, ACCT, BUY, qty); }
    static SimOrder sell(long id, long qty) { return SimOrder.market(id, ACCT, SELL, qty); }

    @Test
    void feesComeOutOfCashAndStaySeparateFromTradingPnl() {
        open(10_000);
        es.submit(buy(1, 2), 2);
        es.submit(sell(2, 2), 3); // buys at 1000, sells at 999: one tick lost on each of 2 contracts
        AccountSnapshot a = account.snapshot();
        assertEquals(-2 * 1250, a.realizedPnlCents());
        assertEquals(4 * FEE, a.feesCents());
        assertEquals(1_000_000 - 2 * 1250 - 4 * FEE, a.cashCents());
        assertEquals(a.cashCents(), a.buyingPowerCents());
    }

    @Test
    void orderBeyondBuyingPowerIsRejectedWhole() {
        open(3_000);
        SimOrder four = buy(1, 4);
        assertFalse(es.submit(four, 2));
        assertEquals(OrderStatus.REJECTED, four.status());
        assertTrue(four.statusReason().contains("buying power"));
        assertTrue(fills.isEmpty());
        assertTrue(es.submit(buy(2, 3), 3)); // exactly affordable
    }

    @Test
    void marginIsPooledAcrossInstruments() {
        open(3_020);
        assertTrue(es.submit(buy(1, 2), 2));
        assertFalse(cl.submit(buy(2, 2), 3));
        assertTrue(cl.submit(buy(3, 1), 4));
    }

    @Test
    void workingOrdersReserveMarginUntilTheyAreCancelled() {
        open(3_000);
        es.submit(SimOrder.limit(1, ACCT, BUY, 3, 990), 2);
        assertEquals(300_000, account.snapshot().marginReservedCents());
        assertEquals(0, account.snapshot().marginUsedCents());
        assertFalse(cl.submit(buy(2, 1), 3));
        es.cancel(1, 4);
        assertEquals(0, account.snapshot().marginReservedCents());
        assertTrue(cl.submit(buy(3, 1), 5));
    }

    @Test
    void exitOrdersNeedNoExtraMargin() {
        open(2_020);
        es.submit(buy(1, 2), 2);                                             // uses nearly everything
        assertTrue(es.submit(SimOrder.stop(2, ACCT, SELL, 2, 990), 3));      // stop-loss
        assertTrue(es.submit(SimOrder.limit(3, ACCT, SELL, 2, 1010), 4));    // and take-profit
        assertEquals(0, account.snapshot().marginReservedCents());
        assertFalse(es.submit(sell(4, 1), 5)); // a third exit could end up 3 short, which is new risk
    }

    @Test
    void unrealisedLossesReduceBuyingPower() {
        open(3_000);
        es.submit(buy(1, 1), 2);
        quote(es, 3, 979, 981); // 20 ticks x $12.50 = $250 down
        AccountSnapshot a = account.snapshot();
        assertEquals(-25_000, a.unrealizedPnlCents());
        assertEquals(300_000 - FEE - 25_000 - 100_000, a.buyingPowerCents());
        assertFalse(cl.submit(buy(2, 2), 4));
    }

    @Test
    void sizeLimitsApplyToOrdersPositionsAndOpenOrders() {
        open(100_000, new RiskLimits(5, 8, 2, Long.MAX_VALUE), LatencyModel.ZERO);
        SimOrder tooBig = buy(1, 6);
        assertFalse(es.submit(tooBig, 2));
        assertTrue(tooBig.statusReason().contains("order size"));
        es.submit(buy(2, 5), 3);
        SimOrder tooMuch = buy(3, 4);
        assertFalse(es.submit(tooMuch, 4));
        assertTrue(tooMuch.statusReason().contains("position could reach 9"));
        es.submit(SimOrder.limit(4, ACCT, SELL, 1, 1010), 5);
        cl.submit(SimOrder.limit(5, ACCT, BUY, 1, 690), 6);
        SimOrder third = SimOrder.limit(6, ACCT, SELL, 1, 1011);
        assertFalse(es.submit(third, 7));
        assertTrue(third.statusReason().contains("open orders"));
    }

    @Test
    void dailyLossLimitBlocksNewRiskButNotExitsUntilTheNextDay() {
        open(10_000, new RiskLimits(100, 100, 100, 50_000), LatencyModel.ZERO);
        es.submit(buy(1, 2), 2);
        quote(es, 3, 978, 980); // 21 ticks x 2 = $525 down
        SimOrder more = cl_buy(2);
        assertFalse(cl.submit(more, 4));
        assertTrue(more.statusReason().contains("daily loss"));
        quote(es, 5, 999, 1001); // recovering doesn't lift the lock
        assertFalse(cl.submit(cl_buy(3), 6));
        assertTrue(es.submit(sell(4, 2), 7));
        account.startNewDay();
        assertEquals(0, account.snapshot().dailyPnlCents());
        assertTrue(cl.submit(cl_buy(5), 8));
    }

    private static SimOrder cl_buy(long id) { return buy(id, 1); }

    @Test
    void marginCallTakesTheLargestLoserFirstAndClosesOnlyWhatItMust() {
        open(4_100);
        es.submit(buy(1, 2), 2);
        cl.submit(buy(2, 2), 3);
        quote(cl, 4, 689, 691);                        // CL: 10 x $10 x 2 = $200 down
        quote(es, 5, 959, 961);                        // ES: 40 x $12.50 x 2 = $1,000 down. Equity $2,892 < $3,200
        assertTrue(calls.isEmpty(), "never in the middle of an instant");
        es.onMarketEvent(new Trade(6, SELL, 959, 1));
        assertEquals(1, calls.size());
        MarginCall call = calls.get(0);
        assertEquals(ES, call.instrument());
        assertEquals(2, call.positionQty());
        assertEquals(289_200, call.equityCents());
        assertEquals(320_000, call.maintenanceMarginCents());
        assertEquals(new Mark(2 * 960, Mark.Basis.MID), call.mark());
        // Each contract closed frees $880, less a $2 fee and a tick of slippage. $628 short of 4 x $880, so one will do.
        assertEquals(1, call.closeQty());
        assertEquals(1, es.positionQty());
        assertEquals(2, cl.positionQty());
        AccountSnapshot a = account.snapshot();
        assertEquals(289_200 - 1250 - FEE, a.equityCents());
        assertTrue(a.equityCents() >= 3 * 88_000, "back above maintenance, with the buffer");
    }

    @Test
    void marginCallCancelsWorkingOrdersEvenOnesInFlightOrThatWouldSelfTrade() {
        open(2_100, RiskLimits.NONE, new FixedLatency(10, 10));
        es.submit(buy(1, 2), 2);                                  // arrives at 12
        es.onMarketEvent(new Trade(20, BUY, 1000, 1));
        SimOrder stop = SimOrder.stop(2, ACCT, SELL, 2, 900);
        es.submit(stop, 21);                                      // arrives at 31
        quote(es, 40, 974, 976);                                  // $625 down: equity $1,471 < $1,600
        SimOrder late = SimOrder.limit(3, ACCT, SELL, 2, 1005);
        es.submit(late, 40);                                      // in flight when the call lands
        es.onMarketEvent(new Trade(41, SELL, 974, 1));
        assertEquals(1, es.positionQty());
        assertEquals(OrderStatus.CANCELED, stop.status());
        assertEquals("margin call", stop.statusReason());
        assertEquals(OrderStatus.CANCELED, late.status());
        account.finish();
        assertEquals(1, es.positionQty(), "nothing else may change the position");
        assertTrue(es.workingOrders().isEmpty());
    }

    @Test
    void liquidationThatCannotFillFullyIsRetriedLater() {
        open(5_050);
        es.submit(buy(1, 5), 2);
        es.onMarketEvent(new Clear(3));
        es.onMarketEvent(new Add(3, 3, BUY, 889, 2));             // only 2 bid
        es.onMarketEvent(new Add(3, 4, SELL, 891, 9));            // 110 x $12.50 x 5 = $6,875 down: nothing can save it
        es.onMarketEvent(new Trade(4, SELL, 889, 1));
        assertEquals(3, es.positionQty());
        assertEquals(2, calls.get(0).closeQty(), "never more than there is to sell to");
        es.onMarketEvent(new Trade(5, SELL, 889, 1));
        es.onMarketEvent(new Trade(6, SELL, 889, 1));
        assertEquals(0, es.positionQty());
        assertEquals(3, calls.size());
    }

    @Test
    void allSessionsShareOneClock() {
        open(10_000);
        es.onMarketEvent(new Trade(100, BUY, 1000, 1));
        assertThrows(CausalityViolationException.class, () -> cl.onMarketEvent(new Trade(99, BUY, 700, 1)));
        assertThrows(CausalityViolationException.class, () -> cl.submit(buy(1, 1), 99));
    }

    @Test
    void ordersThatWouldCorruptTheBooksAreRefusedLoudly() {
        open(10_000);
        es.submit(buy(1, 1), 2);
        assertThrows(IllegalStateException.class, () -> cl.submit(buy(1, 1), 3));
        assertThrows(IllegalArgumentException.class, () -> es.submit(buy(-5, 1), 3));
        assertThrows(IllegalArgumentException.class, () -> es.submit(SimOrder.market(2, 77, Side.BUY, 1), 3));
        assertThrows(IllegalStateException.class, () -> account.openSession(ES, MARGIN, 0, new L3Book(), LatencyModel.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new MarginSpec(100, 200));
    }
}

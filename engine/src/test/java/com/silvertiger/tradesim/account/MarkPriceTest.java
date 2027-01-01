package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.account.Mark.Basis;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.LatencyModel;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Clear;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.accounting.CmeInstruments.EUR_USD;
import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One odd trade must not liquidate a healthy account, and a real crash must. Spreads over 4 ticks are held for 3 seconds. */
class MarkPriceTest {

    static final long ACCT = 1, SECOND = 1_000_000_000L;
    static final MarginSpec MARGIN = new MarginSpec(100_000, 80_000);

    final List<MarginCall> calls = new ArrayList<>();
    final AccountService account = new AccountService(ACCT, 250_000, RiskLimits.NONE, new AccountListener() {
        @Override public void onMarginCall(MarginCall c) { calls.add(c); }
    });
    final TradingSession es = session(ES), cl = session(CL);
    long nextId = 1, nextOrder = 1;

    TradingSession session(InstrumentSpec i) {
        return account.openSession(i, MARGIN, new MarkRules(4, 3 * SECOND), 200, new L3Book(), LatencyModel.ZERO);
    }

    /** Replaces the book. Null leaves that side empty. */
    void quote(TradingSession s, long ts, Integer bid, Integer ask) {
        s.onMarketEvent(new Clear(ts));
        if (bid != null) s.onMarketEvent(new Add(ts, nextId++, BUY, bid, 50));
        if (ask != null) s.onMarketEvent(new Add(ts, nextId++, SELL, ask, 50));
    }

    boolean trade(TradingSession s, Side side, long qty, long ts) {
        return s.submit(SimOrder.market(nextOrder++, ACCT, side, qty), ts);
    }

    void holdTwo(Side side) {
        quote(cl, 0, 699, 700);
        quote(es, 0, 999, 1000);
        assertTrue(trade(es, side, 2, 1));
    }

    @Test
    void oneOddTradeDoesNotLiquidateAHealthyAccount() {
        holdTwo(BUY);
        long before = account.snapshot().equityCents();
        es.onMarketEvent(new Trade(SECOND, SELL, 500, 1)); // half price: $12,500 down if it were believed
        es.onMarketEvent(new Trade(2 * SECOND, SELL, 999, 1));
        assertTrue(calls.isEmpty());
        assertEquals(before, account.snapshot().equityCents());
    }

    @Test
    void aGapInTheBookIsRiddenOut() {
        holdTwo(BUY);
        long before = account.snapshot().equityCents();
        quote(es, SECOND, 900, 1000);
        quote(cl, 3 * SECOND, 699, 700); // the clock moves on, but not for three seconds yet
        assertEquals(new Mark(1999, Basis.HELD), es.mark());
        quote(es, 4 * SECOND - 1, 999, 1000);
        quote(cl, 9 * SECOND, 699, 700);
        assertTrue(calls.isEmpty());
        assertEquals(before, account.snapshot().equityCents());
    }

    @Test
    void aRealCrashWithAWideSpreadStillLiquidates() {
        holdTwo(BUY);
        quote(es, SECOND, 940, 1000);
        quote(es, 2 * SECOND, 930, 990);                     // still falling, still wide: the three seconds don't start again
        quote(cl, 4 * SECOND - 1, 699, 700);
        assertTrue(calls.isEmpty());
        cl.onMarketEvent(new Trade(4 * SECOND, BUY, 700, 1)); // any instrument moves the clock
        assertEquals(1, calls.size());
        MarginCall c = calls.get(0);
        assertEquals(new Mark(2 * 930, Basis.CLOSING_PRICE), c.mark()); // $1,750 down on 2
        assertEquals(2, c.closeQty(), "$746 is left, which can't back even one contract");
    }

    @Test
    void shortPositionsAreValuedAtTheOffer() {
        holdTwo(SELL);
        quote(es, SECOND, 999, 1060);
        quote(cl, 5 * SECOND, 699, 700);
        assertEquals(Basis.CLOSING_PRICE, calls.get(0).mark().basis());
        assertEquals(2 * 1060, calls.get(0).mark().halfTicks());
    }

    @Test
    void withNobodyToSellToItWaitsAndThenLiquidatesAtOnce() {
        holdTwo(BUY);
        long before = account.snapshot().equityCents();
        quote(es, SECOND, null, 1000);
        quote(cl, 60 * SECOND, 699, 700);
        assertEquals(new Mark(1999, Basis.NO_PRICE), es.mark());
        assertEquals(before, account.snapshot().equityCents());
        assertTrue(calls.isEmpty(), "no stream of orders that can't fill");

        SimOrder more = SimOrder.market(50, ACCT, BUY, 1);
        assertFalse(cl.submit(more, 61 * SECOND), "no new risk anywhere while ES can't be valued");
        assertTrue(more.statusReason().contains("nobody is bidding for ES"), more.statusReason());
        assertTrue(es.submit(SimOrder.stop(51, ACCT, SELL, 2, 990), 61 * SECOND), "orders that reduce risk still go");

        quote(es, 62 * SECOND, 920, 1000); // a bid at last, far below
        assertTrue(calls.isEmpty());
        quote(cl, 62 * SECOND + 1, 699, 700);
        assertFalse(calls.isEmpty(), "it has been doubtful for a minute, so there is no more waiting");
        assertEquals(2 * 920, calls.get(0).mark().halfTicks());
    }

    @Test
    void aFallIsNotForgottenWhenTheBidsThenVanish() {
        holdTwo(BUY);
        quote(es, SECOND, 980, 1000);
        quote(cl, 5 * SECOND, 699, 700);
        assertEquals(new Mark(2 * 980, Basis.CLOSING_PRICE), es.mark());
        quote(es, 6 * SECOND, null, 1000);
        quote(cl, 7 * SECOND, 699, 700);
        assertEquals(new Mark(2 * 980, Basis.NO_PRICE), es.mark());
        quote(es, 8 * SECOND, 999, 1000);
        quote(es, 9 * SECOND, null, 1000);
        quote(cl, 20 * SECOND, 699, 700);
        assertEquals(new Mark(1999, Basis.NO_PRICE), es.mark(), "but once it has recovered, the old low no longer counts");
    }

    @Test
    void youCannotOpenWhatYouCouldNotClose() {
        quote(es, 1, null, 1000);
        SimOrder o = SimOrder.market(1, ACCT, BUY, 1);
        assertFalse(es.submit(o, 2));
        assertTrue(o.statusReason().contains("couldn't get out"), o.statusReason());
        quote(es, 3, 990, null);
        assertFalse(es.submit(SimOrder.limit(2, ACCT, SELL, 1, 1000), 4));
        assertTrue(es.submit(SimOrder.limit(3, ACCT, BUY, 1, 980), 5));
    }

    @Test
    void aPositionIsNotSoldIntoAMomentaryGapEvenIfAnotherCausedTheCall() {
        holdTwo(BUY);
        quote(es, SECOND, 800, 1000);                        // ES is being held
        assertFalse(trade(cl, BUY, 1, SECOND + 1));          // $2,000 of $2,484 is in use
        assertEquals(Basis.HELD, es.mark().basis());
        quote(es, SECOND + 2, 999, 1000);
        quote(es, 2 * SECOND, 959, 961);                     // now an honest fall of $1,000
        quote(es, 2 * SECOND + 1, 700, 961);                 // liquidated at 959, in the instant before the bids vanish
        assertEquals(1, calls.size());
        assertEquals(new Mark(1920, Basis.MID), calls.get(0).mark());
        long left = es.positionQty();
        cl.onMarketEvent(new Trade(3 * SECOND, BUY, 700, 1));
        assertEquals(left, es.positionQty(), "held: nothing is sold at 700");
    }

    @Test
    void aCrossedBookIsNotTrusted() {
        holdTwo(BUY);
        quote(es, SECOND, 1003, 1000);
        quote(cl, SECOND + 1, 699, 700);
        assertEquals(new Mark(1999, Basis.HELD), es.mark());
    }

    @Test
    void slippageFurtherIntoTheBookIsPaidForByClosingMore() {
        AccountService a = new AccountService(ACCT, 2_000_000, RiskLimits.NONE, new AccountListener() {
            @Override public void onMarginCall(MarginCall c) { calls.add(c); }
        });
        TradingSession s = a.openSession(ES, MARGIN, new MarkRules(4, 3 * SECOND), 200, new L3Book(), LatencyModel.ZERO);
        quote(s, 1, 999, 1000);
        trade(s, BUY, 19, 2);
        s.onMarketEvent(new Clear(3));
        s.onMarketEvent(new Add(3, 9_001, SELL, 981, 50));
        s.onMarketEvent(new Add(3, 9_002, BUY, 979, 2));
        s.onMarketEvent(new Add(3, 9_003, BUY, 940, 50));
        s.onMarketEvent(new Trade(4, SELL, 979, 1)); // 20 x $12.50 x 19 = $4,750 down: $15,212 against $15,200. Still fine
        assertTrue(calls.isEmpty());
        s.onMarketEvent(new Clear(5));
        s.onMarketEvent(new Add(5, 9_004, SELL, 980, 50));
        s.onMarketEvent(new Add(5, 9_005, BUY, 978, 2));
        s.onMarketEvent(new Add(5, 9_006, BUY, 940, 50));
        s.onMarketEvent(new Trade(6, SELL, 978, 1)); // one tick lower: $14,974.50, and $16,720 is safe
        // 2 at 978 make up $865.50 each and leave $14.50. Going on to 940 makes up $390.50 each, so one more is enough.
        assertEquals(3, calls.get(0).closeQty());
        assertEquals(16, s.positionQty());
        AccountSnapshot after = a.snapshot();
        assertTrue(after.equityCents() >= 16 * 88_000 && after.equityCents() < 16 * 88_000 + 40_000, "safe, and no more than that");
    }

    @Test
    void halfATickIsExactAndHalfACentGoesAgainstTheTrader() {
        AccountService a = new AccountService(ACCT, 10_000_000, RiskLimits.NONE, AccountListener.NONE);
        TradingSession fx = a.openSession(EUR_USD, MARGIN, 0, new L3Book(), LatencyModel.ZERO);
        quote(fx, 1, 20_000, 20_001);
        trade(fx, BUY, 1, 2);
        assertEquals(-313, a.snapshot().unrealizedPnlCents()); // half of $6.25
        trade(fx, SELL, 1, 3);
        trade(fx, SELL, 1, 4);
        assertEquals(-313, a.snapshot().unrealizedPnlCents());
    }

    @Test
    void settingsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> new MarkRules(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new MarkRules(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new MarginSpec(100, 80, -1));
    }
}

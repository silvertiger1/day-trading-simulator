package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.CmeInstruments;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.JitteredLatency;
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
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Many random accounts trade all five instruments until most are liquidated, in markets whose spreads sometimes blow out
 * and whose bids or offers sometimes vanish. After every step the account's money is compared with totals this test keeps
 * itself from raw fills, and every margin call with a slow, separate reading of the rules.
 */
class AccountReconciliationTest {

    static final long ACCT = 1, START = 1_000_000, FEE = 210;
    static final MarginSpec MARGIN = new MarginSpec(40_000, 38_000, 3_000);
    static final long SAFE = 41_000;
    static final long MAX_POSITION = 12;
    static final MarkRules RULES = new MarkRules(4, 12);

    /** One instrument's best prices at the end of an instant. Null: nobody there. */
    private record Quote(long ts, Long bid, Long ask) {
        boolean good() { return bid != null && ask != null && ask - bid <= 4; }
    }

    /** Everything worked out again from the whole history, the slow way. */
    private static final class Shadow implements AccountListener {
        long cash = START;           // raw money in and out, including the full contract value of every trade
        long now;
        final long[] position = new long[6];
        final long[] lastFill = new long[6];
        final List<List<Quote>> quotes = new ArrayList<>();
        final long[] kinds = new long[4];
        long fills, calls, partial;
        MarginCall expectedFill;

        Shadow() { for (int i = 0; i < 6; i++) quotes.add(new ArrayList<>()); }

        Mark mark(int i) {
            List<Quote> q = quotes.get(i);
            int good = q.size() - 1;
            while (good >= 0 && !q.get(good).good()) good--;
            Quote latest = q.get(q.size() - 1);
            if (good == q.size() - 1) return new Mark(latest.bid + latest.ask, Mark.Basis.MID);
            long held = good < 0 ? 2 * lastFill[i] : q.get(good).bid + q.get(good).ask;
            Long exit = position[i] > 0 ? latest.bid : latest.ask;
            boolean waiting = good >= 0 && now - q.get(good + 1).ts < RULES.holdNanos();
            if (exit == null) {
                for (int n = q.size() - 1; n > good && !waiting; n--) {
                    Long seen = position[i] > 0 ? q.get(n).bid : q.get(n).ask;
                    if (seen != null) return new Mark(2 * seen, Mark.Basis.NO_PRICE);
                }
                return new Mark(held, Mark.Basis.NO_PRICE);
            }
            return waiting ? new Mark(held, Mark.Basis.HELD) : new Mark(2 * exit, Mark.Basis.CLOSING_PRICE);
        }

        /** What the position would fetch at its mark, in half cents. */
        long value2(InstrumentSpec i) {
            int k = (int) i.id();
            return position[k] == 0 ? 0 : position[k] * mark(k).halfTicks() * i.tickValueCents();
        }

        /** Equity in half cents, from cash flow: no entry prices, lots or realised P&L involved. */
        long equity2() {
            long sum = 2 * cash;
            for (InstrumentSpec i : CmeInstruments.ALL) sum += value2(i);
            return sum;
        }

        long contracts() {
            long n = 0;
            for (long p : position) n += Math.abs(p);
            return n;
        }

        boolean canClose(int i) {
            if (position[i] == 0) return false;
            Mark.Basis b = mark(i).basis();
            return b == Mark.Basis.MID || b == Mark.Basis.CLOSING_PRICE;
        }

        @Override public void onFill(BookedFill b, long fee) {
            int i = (int) b.instrument().id();
            if (b.fill().orderId() < 0) {
                assertEquals(expectedFill.liquidationOrderId(), b.fill().orderId());
                assertEquals(expectedFill.closeQty(), b.fill().qty(), "filled at once and in full");
            }
            long signed = (b.fill().side() == Side.BUY ? 1 : -1) * b.fill().qty();
            cash -= signed * b.fill().priceTicks() * b.instrument().tickValueCents() + FEE * b.fill().qty();
            position[i] += signed;
            lastFill[i] = b.fill().priceTicks();
            fills++;
        }

        @Override public void onMarginCall(MarginCall c) {
            now = c.tsNanos();
            int i = (int) c.instrument().id();
            calls++;
            expectedFill = c;
            assertEquals(position[i], c.positionQty());
            assertEquals(mark(i), c.mark());
            assertEquals(Math.floorDiv(equity2(), 2), c.equityCents(), 3); // each instrument may round off half a cent
            kinds[c.mark().basis().ordinal()]++;
            assertTrue(canClose(i));
            assertTrue(c.equityCents() < SAFE * contracts());

            // Try every number of contracts in turn and take the first that is enough.
            Quote q = quotes.get(i).get(quotes.get(i).size() - 1);
            long exit = position[i] > 0 ? q.bid : q.ask, held = Math.abs(position[i]);
            long slip2 = Math.abs(2 * exit - c.mark().halfTicks()) * c.instrument().tickValueCents();
            long enough = held;
            for (long n = held; n >= 1; n--) {
                if (2 * c.equityCents() - n * (slip2 + 2 * FEE) >= 2 * SAFE * (contracts() - n)) enough = n;
            }
            assertEquals(enough, c.closeQty(), "no more than it takes");
            if (c.closeQty() < held) partial++;
        }
    }

    @Test
    void moneyAndMarginReconcileAfterEveryStep() {
        long fills = 0, calls = 0, partial = 0, rejected = 0, blocked = 0;
        long[] kinds = new long[4], seen = new long[4];
        for (int seed = 0; seed < 200; seed++) {
            SplittableRandom rng = new SplittableRandom(seed);
            Shadow shadow = new Shadow();
            AccountService account = new AccountService(ACCT, START, new RiskLimits(6, MAX_POSITION, 25, Long.MAX_VALUE), shadow);
            List<TradingSession> sessions = new ArrayList<>();
            long[] price = new long[6];
            long ts = 1, realId = 1, orderId = 1;
            for (InstrumentSpec i : CmeInstruments.ALL) {
                TradingSession s = account.openSession(i, MARGIN, RULES, FEE, new L3Book(), new JitteredLatency(1, 1, 3, seed));
                sessions.add(s);
                int k = (int) i.id();
                price[k] = 20_000;
                s.onMarketEvent(new Add(ts, realId++, Side.BUY, 19_999, 30));
                s.onMarketEvent(new Add(ts, realId++, Side.SELL, 20_001, 30));
                shadow.quotes.get(k).add(new Quote(ts, 19_999L, 20_001L));
            }
            for (int step = 0; step < 500; step++) {
                TradingSession s = sessions.get(rng.nextInt(5));
                int k = (int) s.instrument().id();
                ts += rng.nextInt(1, 5);
                // Time moves on before the book changes: the event below deletes an order that doesn't exist.
                s.onMarketEvent(new Delete(ts, Long.MAX_VALUE));
                shadow.now = ts;
                AccountSnapshot settled = account.snapshot();
                boolean couldCloseSomething = false;
                for (int i = 1; i <= 5; i++) couldCloseSomething |= shadow.canClose(i);
                assertTrue(settled.equityCents() >= settled.maintenanceMarginCents() || !couldCloseSomething,
                        "no position that could be closed may be left under-margined");

                s.onMarketEvent(new Clear(ts));
                long p = price[k] += rng.nextInt(-9, 10);
                int weather = rng.nextInt(12); // mostly calm
                long gap = weather < 9 ? 1 : 3 + rng.nextInt(25);
                Long bid = weather == 10 ? null : (Long) (p - gap), ask = weather == 11 ? null : (Long) (p + gap);
                if (bid != null) s.onMarketEvent(new Add(ts, realId++, Side.BUY, bid, 30));
                if (ask != null) s.onMarketEvent(new Add(ts, realId++, Side.SELL, ask, 30));
                s.onMarketEvent(new Trade(ts, rng.nextBoolean() ? Side.BUY : Side.SELL, p + rng.nextInt(-40, 41), 1 + rng.nextInt(3)));
                shadow.quotes.get(k).add(new Quote(ts, bid, ask));

                boolean stuck = false;
                for (int i = 1; i <= 5; i++) stuck |= shadow.position[i] != 0 && shadow.mark(i).basis() == Mark.Basis.NO_PRICE;
                long risk = account.snapshot().marginUsedCents() + account.snapshot().marginReservedCents();
                SimOrder o = order(orderId++, rng, p);
                boolean sent = s.submit(o, ts);
                if (!sent) {
                    rejected++;
                    assertEquals(OrderStatus.REJECTED, o.status());
                    if (o.statusReason().startsWith("nobody is ")) blocked++;
                } else if (stuck) {
                    assertTrue(account.snapshot().marginUsedCents() + account.snapshot().marginReservedCents() <= risk, "no new risk");
                }
                if (rng.nextInt(4) == 0) s.cancel(orderId - 1 - rng.nextInt(10), ts);

                AccountSnapshot a = account.snapshot();
                for (TradingSession x : sessions) {
                    int i = (int) x.instrument().id();
                    assertEquals(shadow.position[i], x.positionQty());
                    assertTrue(Math.abs(x.positionQty()) <= MAX_POSITION, "position limit");
                    if (shadow.position[i] != 0) {
                        assertEquals(shadow.mark(i), x.mark());
                        seen[x.mark().basis().ordinal()]++;
                    }
                }
                assertEquals(Math.floorDiv(shadow.equity2(), 2), a.equityCents(), 3, "equity vs raw cash flow");
                assertEquals(START + a.realizedPnlCents() - a.feesCents(), a.cashCents());
            }
            account.finish();
            fills += shadow.fills;
            calls += shadow.calls;
            partial += shadow.partial;
            for (int i = 0; i < 4; i++) kinds[i] += shadow.kinds[i];
        }
        System.out.printf("reconciled: %,d fills, %,d margin calls (%,d partial, %,d at the mid, %,d at the closing price), %,d rejected"
                + " orders (%,d with nobody to close against)%n", fills, calls, partial, kinds[0], kinds[2], rejected, blocked);
        System.out.printf("marks checked: %,d mid, %,d held, %,d closing price, %,d no price%n", seen[0], seen[1], seen[2], seen[3]);
        assertTrue(fills > 10_000 && partial > 50 && kinds[2] > 10 && blocked > 100 && rejected > 1_000, "stream must exercise the rules");
        for (long n : seen) assertTrue(n > 1_000, "every kind of mark must come up");
    }

    private static SimOrder order(long id, SplittableRandom rng, long p) {
        Side side = rng.nextBoolean() ? Side.BUY : Side.SELL;
        int away = side == Side.BUY ? -1 : 1;
        long qty = 1 + rng.nextInt(7);
        return switch (rng.nextInt(4)) {
            case 0 -> SimOrder.limit(id, ACCT, side, qty, p + away * rng.nextInt(1, 8));
            case 1 -> SimOrder.stop(id, ACCT, side, qty, p - away * rng.nextInt(1, 8));
            case 2 -> SimOrder.trailingStop(id, ACCT, side, qty, rng.nextInt(1, 8));
            default -> SimOrder.market(id, ACCT, side, qty);
        };
    }
}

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
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Many random accounts trade all five instruments until most are liquidated. After every step the account's money is
 * compared with totals this test keeps itself from raw fills, and the margin rules are checked from the outside.
 */
class AccountReconciliationTest {

    static final long ACCT = 1, START = 1_000_000, FEE = 210;
    static final MarginSpec MARGIN = new MarginSpec(40_000, 38_000);
    static final long MAX_POSITION = 12;

    private static final class Totals implements AccountListener {
        long cash = START;           // raw money in and out, including the full contract value of every trade
        final long[] position = new long[6];
        long fills, liquidations;
        @Override public void onFill(BookedFill b, long fee) {
            long signed = (b.fill().side() == Side.BUY ? 1 : -1) * b.fill().qty();
            cash -= signed * b.fill().priceTicks() * b.instrument().tickValueCents() + FEE * b.fill().qty();
            position[(int) b.instrument().id()] += signed;
            fills++;
        }
        @Override public void onMarginCall(MarginCall c) {
            assertTrue(c.equityCents() < c.maintenanceMarginCents());
            liquidations++;
        }
    }

    @Test
    void moneyAndMarginReconcileAfterEveryStep() {
        long fills = 0, liquidations = 0, rejected = 0;
        for (int seed = 0; seed < 200; seed++) {
            SplittableRandom rng = new SplittableRandom(seed);
            Totals totals = new Totals();
            AccountService account = new AccountService(ACCT, START, new RiskLimits(6, MAX_POSITION, 25, Long.MAX_VALUE), totals);
            List<TradingSession> sessions = new ArrayList<>();
            long[] price = new long[6], last = new long[6], quoteId = new long[6];
            for (InstrumentSpec i : CmeInstruments.ALL) {
                sessions.add(account.openSession(i, MARGIN, FEE, new L3Book(), new JitteredLatency(1, 1, 3, seed)));
                price[(int) i.id()] = 20_000;
            }
            long ts = 1, realId = 1, orderId = 1;
            for (int step = 0; step < 500; step++) {
                TradingSession s = sessions.get(rng.nextInt(5));
                int k = (int) s.instrument().id();
                ts += rng.nextInt(1, 5);
                // New instant: any margin call from the last one is settled before this event is applied.
                s.onMarketEvent(new Delete(ts, quoteId[k]));
                AccountSnapshot settled = account.snapshot();
                assertTrue(settled.equityCents() >= settled.maintenanceMarginCents() || settled.marginUsedCents() == 0,
                        "no position may be left under-margined");
                s.onMarketEvent(new Delete(ts, quoteId[k] + 1));
                long p = price[k] += rng.nextInt(-9, 10);
                quoteId[k] = realId;
                s.onMarketEvent(new Add(ts, realId++, Side.BUY, p - 1, 30));
                s.onMarketEvent(new Add(ts, realId++, Side.SELL, p + 1, 30));
                s.onMarketEvent(new Trade(ts, rng.nextBoolean() ? Side.BUY : Side.SELL, p, 1 + rng.nextInt(3)));
                last[k] = p;

                SimOrder o = order(orderId++, rng, p);
                boolean sent = s.submit(o, ts);
                if (!sent) { rejected++; assertEquals(OrderStatus.REJECTED, o.status()); }
                if (rng.nextInt(4) == 0) s.cancel(orderId - 1 - rng.nextInt(10), ts);

                AccountSnapshot a = account.snapshot();
                long marked = totals.cash;
                for (TradingSession x : sessions) {
                    int i = (int) x.instrument().id();
                    assertEquals(totals.position[i], x.positionQty());
                    assertTrue(Math.abs(x.positionQty()) <= MAX_POSITION, "position limit");
                    marked += totals.position[i] * (last[i] == 0 ? 0 : last[i]) * x.instrument().tickValueCents();
                }
                assertEquals(marked, a.equityCents(), "equity vs raw cash flow");
                assertEquals(START + a.realizedPnlCents() - a.feesCents(), a.cashCents());
            }
            account.finish();
            fills += totals.fills;
            liquidations += totals.liquidations;
        }
        System.out.printf("reconciled: %,d fills, %,d margin calls, %,d rejected orders%n", fills, liquidations, rejected);
        assertTrue(fills > 10_000 && liquidations > 50 && rejected > 1_000, "stream must exercise the rules");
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

package com.silvertiger.tradesim.demo;

import com.silvertiger.tradesim.account.AccountListener;
import com.silvertiger.tradesim.account.AccountService;
import com.silvertiger.tradesim.account.AccountSnapshot;
import com.silvertiger.tradesim.account.MarginCall;
import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.account.TradingSession;
import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.matching.LatencyModel;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;

import java.math.BigDecimal;
import java.util.Locale;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;

/** Two instruments, one pool of margin, an odd trade that is ignored and a fall that isn't. Prices, margins and fees are invented for the example. */
public final class MarginCallDemo {

    private static final long SECOND = 1_000_000_000L;

    public static void main(String[] args) {
        AccountService account = new AccountService(1, 500_000, new RiskLimits(5, 5, 10, 400_000), new Printer());
        MarginSpec margin = new MarginSpec(100_000, 80_000);
        TradingSession es = account.openSession(ES, margin, 225, new L3Book(), LatencyModel.ZERO);
        TradingSession cl = account.openSession(CL, margin, 225, new L3Book(), LatencyModel.ZERO);
        es.onMarketEvent(new Add(1, 1, Side.SELL, 24_000, 10));
        es.onMarketEvent(new Add(1, 2, Side.BUY, 23_999, 10));
        cl.onMarketEvent(new Add(1, 1, Side.SELL, 7_000, 10));
        cl.onMarketEvent(new Add(1, 2, Side.BUY, 6_999, 10));

        es.submit(SimOrder.market(1, 1, Side.BUY, 2), 2);
        cl.submit(SimOrder.market(2, 1, Side.BUY, 2), 3);
        print(account, es);
        cl.submit(SimOrder.market(3, 1, Side.BUY, 2), 4);          // refused: not enough margin left

        System.out.println("\nOne odd ES trade at 5500.00. The order book hasn't moved.");
        es.onMarketEvent(new Trade(5, Side.SELL, 22_000, 1));
        cl.onMarketEvent(new Trade(6, Side.BUY, 7_000, 1));
        print(account, es);

        System.out.println("\nThe ES bids drop to 5978.00 and the offers stay where they are.");
        es.onMarketEvent(new Delete(SECOND, 2));
        es.onMarketEvent(new Add(SECOND, 3, Side.BUY, 23_912, 10));
        cl.onMarketEvent(new Trade(2 * SECOND, Side.BUY, 7_000, 1));
        print(account, es);

        System.out.println("\nThree seconds later they still haven't come back.");
        cl.onMarketEvent(new Trade(4 * SECOND, Side.BUY, 7_000, 1));
        print(account, es);
    }

    private static void print(AccountService account, TradingSession es) {
        AccountSnapshot a = account.snapshot();
        System.out.printf("  ES valued at %s (%s)%n", ES.tickSize().multiply(BigDecimal.valueOf(es.mark().halfTicks())).divide(BigDecimal.TWO),
                es.mark().basis());
        System.out.printf("  equity %s   buying power %s   maintenance %s   fees %s%n", usd(a.equityCents()),
                usd(a.buyingPowerCents()), usd(a.maintenanceMarginCents()), usd(a.feesCents()));
    }

    private static final class Printer implements AccountListener {
        @Override public void onFill(BookedFill b, long fee) {
            System.out.printf("Filled   %-4s %d %s @ %s   trading P&L %s%n", b.fill().side(), b.fill().qty(),
                    b.instrument().symbol(), b.instrument().toPrice(b.fill().priceTicks()), usd(b.realizedPnlCents()));
        }

        @Override public void onOrderUpdated(SimOrder o) {
            if (o.statusReason() != null) System.out.printf("%-8s %s %d   %s%n", o.status(), o.side(), o.qty(), o.statusReason());
        }

        @Override public void onMarginCall(MarginCall c) {
            System.out.printf("MARGIN CALL   equity %s is below %s: closing %d of %+d %s%n", usd(c.equityCents()),
                    usd(c.maintenanceMarginCents()), c.closeQty(), c.positionQty(), c.instrument().symbol());
        }
    }

    private static String usd(long cents) {
        return String.format(Locale.ROOT, "%s$%,d.%02d", cents < 0 ? "-" : "", Math.abs(cents) / 100, Math.abs(cents) % 100);
    }
}

package com.silvertiger.tradesim.demo;

import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.CmeInstruments;
import com.silvertiger.tradesim.accounting.FillEngine;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.accounting.LotConsumption;
import com.silvertiger.tradesim.accounting.PositionLedger;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;

import java.util.Locale;

/** A short scripted ES session: scale in, get stopped into a reversal, and print the lot-by-lot audit trail. */
public final class FifoDemo {

    private static final InstrumentSpec ES = CmeInstruments.ES;
    private static final long ACCOUNT = 1;

    public static void main(String[] args) {
        PositionLedger ledger = new PositionLedger();
        MatchingEngine engine = new MatchingEngine(new L3Book(), new FillEngine(ES, ledger, FifoDemo::print));

        // Invented quotes, not market data. Prices are in ticks: 24000 x 0.25 = 6000.00
        engine.onMarketEvent(new Add(1, 1, Side.SELL, 24_000, 2));
        engine.submit(SimOrder.market(101, ACCOUNT, Side.BUY, 2), 2);          // long 2 @ 6000.00
        engine.onMarketEvent(new Delete(3, 1));
        engine.onMarketEvent(new Add(4, 2, Side.SELL, 24_008, 3));
        engine.submit(SimOrder.limit(102, ACCOUNT, Side.BUY, 3, 24_008), 5);   // adds 3 @ 6002.00
        engine.onMarketEvent(new Delete(6, 2));

        engine.submit(SimOrder.stop(103, ACCOUNT, Side.SELL, 6, 24_004), 7);   // stop at 6001.00, 1 more than we hold
        engine.onMarketEvent(new Add(8, 3, Side.BUY, 24_004, 1));
        engine.onMarketEvent(new Add(9, 4, Side.BUY, 24_003, 10));
        engine.onMarketEvent(new Trade(10, Side.SELL, 24_004, 1));             // triggers the stop
        engine.onMarketEvent(new Delete(10, 3));                               // that trade took the 6001.00 bid
        engine.drainScheduled();                                               // so the stop slips to 6000.75

        var position = ledger.position(ACCOUNT, ES);
        long mark = 24_001;
        System.out.printf(Locale.ROOT, "%nPosition %+d ES, realised %s, unrealised %s at %s%n", position.qty(),
                usd(position.realizedPnlCents()), usd(ledger.unrealizedPnlCents(ACCOUNT, ES, mark)), ES.toPrice(mark));
    }

    private static void print(BookedFill b) {
        System.out.printf(Locale.ROOT, "Fill #%d  %-4s %d ES @ %s%n", b.fillId(), b.fill().side(), b.fill().qty(),
                ES.toPrice(b.fill().priceTicks()));
        for (LotConsumption c : b.consumptions()) {
            System.out.printf(Locale.ROOT, "    closed %d of lot %d   %s -> %s   %s%n", c.qtyConsumed(), c.lotId(),
                    ES.toPrice(c.entryPriceTicks()), ES.toPrice(c.exitPriceTicks()), usd(c.realizedPnlCents()));
        }
        b.opened().ifPresent(l -> System.out.printf(Locale.ROOT, "    opened lot %d     %s %d @ %s%n",
                l.id(), l.side(), l.qtyOpened(), ES.toPrice(l.entryPriceTicks())));
    }

    private static String usd(long cents) {
        return String.format(Locale.ROOT, "%s$%,d.%02d", cents < 0 ? "-" : "+", Math.abs(cents) / 100, Math.abs(cents) % 100);
    }
}

package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.persistence.MarketEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyntheticMarketTest {

    @Test
    void behavesLikeAnExchange() {
        List<MarketEvent> events = SyntheticMarket.generate(ES, 1_000, 1_800, 30, 24_000, 7);
        L3Book book = new L3Book();
        long last = 0, trades = 0, lowest = Long.MAX_VALUE, highest = 0, owed = 0;
        for (int n = 0; n < events.size(); n++) {
            RealMarketEvent e = events.get(n).event();
            assertTrue(e.tsNanos() >= last, "time never goes back");
            last = e.tsNanos();
            if (e instanceof RealMarketEvent.Trade t) {
                assertEquals(0, owed, "every trade is taken out of the book in full");
                assertEquals(book.levelsFromBest(t.aggressor().opposite()).next().priceTicks(), t.priceTicks(), "trades happen at the best price");
                owed = t.qty();
                trades++;
                lowest = Math.min(lowest, t.priceTicks());
                highest = Math.max(highest, t.priceTicks());
            } else if (owed > 0) {
                long id = e instanceof RealMarketEvent.Delete d ? d.orderId() : ((RealMarketEvent.Modify) e).orderId();
                long after = e instanceof RealMarketEvent.Modify m ? m.qty() : 0;
                owed -= book.order(id).orElseThrow().qty() - after;
            }
            book.apply(e);
            boolean instantOver = n + 1 == events.size() || events.get(n + 1).event().tsNanos() > last;
            if (instantOver) {
                assertTrue(book.levelsFromBest(Side.BUY).next().priceTicks() < book.levelsFromBest(Side.SELL).next().priceTicks(), "never crossed");
            }
        }
        System.out.printf("practice market: %,d events, %,d trades, %s to %s%n", events.size(), trades, ES.toPrice(lowest), ES.toPrice(highest));
        assertTrue(trades > 1_000 && highest - lowest > 20, "there is something to trade");
        assertTrue(lowest > 23_000 && highest < 25_000, "and it doesn't run away");
    }

    @Test
    void theSameSeedGivesTheSameMarket() {
        assertEquals(SyntheticMarket.generate(ES, 0, 60, 30, 24_000, 7), SyntheticMarket.generate(ES, 0, 60, 30, 24_000, 7));
        assertNotEquals(SyntheticMarket.generate(ES, 0, 60, 30, 24_000, 7), SyntheticMarket.generate(ES, 0, 60, 30, 24_000, 8));
    }
}

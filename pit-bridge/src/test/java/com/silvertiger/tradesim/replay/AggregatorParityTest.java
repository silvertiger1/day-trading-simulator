package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.DataGenerator;
import com.quantrse.orderbook.Message;
import com.quantrse.orderbook.OrderBookAggregator;
import com.quantrse.orderbook.OrderBookSnapshot;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.PriceLevel;
import org.junit.jupiter.api.Test;

import java.util.Iterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The adapter + L3Book and pit-order-book's OrderBookAggregator must publish identical top-10 L2 state
 * after every message of an L3-consistent stream, including when the book is far deeper than 10 levels.
 */
class AggregatorParityTest {

    private static final PriceScale SCALE = new PriceScale(DataGenerator.TICK_SIZE);

    private static boolean sameTop10(L3Book book, Side side, double[] prices, long[] vols) {
        Iterator<PriceLevel> it = book.levelsFromBest(side);
        for (int i = 0; i < prices.length; i++) {
            boolean l3Has = it.hasNext();
            boolean aggHas = vols[i] > 0;
            if (l3Has != aggHas) return false;
            if (!l3Has) continue;
            PriceLevel l = it.next();
            if (l.priceTicks() != SCALE.toTicks(prices[i]) || l.qty() != vols[i]) return false;
        }
        return true;
    }

    private static void assertParity(long seed, int n) {
        L3Book book = new L3Book();
        OrderBookAggregator agg = new OrderBookAggregator();
        PitMessageAdapter adapter = new PitMessageAdapter(SCALE, PitMessageAdapter.SystemMessagePolicy.IGNORE);
        int deepest = 0;

        for (Message m : DataGenerator.generateMessages(n, seed)) {
            adapter.translate(m, book).forEach(book::apply);
            agg.applyMessage(m);
            OrderBookSnapshot s = agg.snapshot(m.timestampNs());
            assertTrue(sameTop10(book, Side.BUY, s.bidPrices, s.bidVolumes), "bid mismatch, seed " + seed + " seq " + m.seqNum());
            assertTrue(sameTop10(book, Side.SELL, s.askPrices, s.askVolumes), "ask mismatch, seed " + seed + " seq " + m.seqNum());
            deepest = Math.max(deepest, Math.max(agg.levelCount('B'), agg.levelCount('A')));
        }
        assertEquals(0, adapter.stats().anomalies());
        assertTrue(deepest > 10, "stream never exceeded the 10-level window, so depth wasn't exercised");
    }

    @Test
    void parityOnTheDefaultBenchmarkStream() {
        assertParity(42L, 200_000);
    }

    @Test
    void parityAcrossSeeds() {
        for (long seed = 1; seed <= 5; seed++) assertParity(seed, 20_000);
    }
}

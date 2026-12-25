package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.accounting.CmeInstruments;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.PriceLevel;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Clear;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Delete;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Modify;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import com.silvertiger.tradesim.persistence.MarketEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.accounting.CmeInstruments.EUR_USD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabentoMboReaderTest {

    static final long T0 = FakeExchange.MIDNIGHT;
    static final String OPEN = T0 + ",0,160,1,7,R,N,,0,0,0,40,0,0\n"
            + T0 + ",0,160,1,7,A,B,6000000000000,5,0,11,40,0,0\n"
            + T0 + ",0,160,1,7,A,A,6000250000000,14,0,12,168,0,0\n";

    @TempDir Path dir;

    Path file(String rows) throws IOException {
        return Files.writeString(Files.createTempFile(dir, "mbo", ".csv"), FakeExchange.HEADER + "\n" + rows);
    }

    List<RealMarketEvent> read(String rows) throws IOException {
        try (DatabentoMboReader r = new DatabentoMboReader(file(rows), ES)) {
            List<RealMarketEvent> out = new ArrayList<>();
            for (DatabentoMboReader.Group g = r.next(); g != null; g = r.next()) out.addAll(g.events());
            return out;
        }
    }

    String problem(String rows) {
        return assertThrows(MarketDataFormatException.class, () -> read(rows)).getMessage();
    }

    static String describe(L3Book book) {
        StringBuilder s = new StringBuilder();
        for (Side side : Side.values()) {
            for (Iterator<PriceLevel> it = book.levelsFromBest(side); it.hasNext(); ) {
                long price = it.next().priceTicks();
                s.append(price).append(':');
                book.queueAt(side, price).forEach((id, qty) -> s.append(id).append('x').append(qty).append(' '));
            }
            s.append('|');
        }
        return s.toString();
    }

    /** Every order, at every price, in the right place in its queue, after every single event. All five products. */
    @Test
    void bookMatchesTheExchangeAfterEveryEvent() throws IOException {
        long compared = 0;
        for (InstrumentSpec i : CmeInstruments.ALL) {
            long tick = i.tickSize().movePointRight(9).longValueExact();
            FakeExchange x = new FakeExchange(tick, 7, i.id()).run(8_000, 20_000);
            L3Book book = new L3Book();
            try (DatabentoMboReader r = new DatabentoMboReader(Files.writeString(dir.resolve(i.symbol() + ".csv"), x.csv), i)) {
                long trades = 0, qty = 0;
                for (DatabentoMboReader.Group g = r.next(); g != null; g = r.next()) {
                    boolean deltaSeen = false;
                    for (RealMarketEvent e : g.events()) {
                        assertEquals(g.ts(), e.tsNanos());
                        if (e instanceof Trade t) {
                            assertTrue(!deltaSeen, "trades must come before the changes they cause");
                            trades++;
                            qty += t.qty();
                        } else {
                            deltaSeen = true;
                        }
                        book.apply(e);
                    }
                    assertEquals(x.bookAt.get(g.ts()), describe(book), "book at " + g.ts());
                    compared++;
                }
                assertEquals(x.trades, trades);
                assertEquals(x.tradedQty, qty);
                ImportStats s = r.stats();
                assertEquals(0, s.anomalies());
                assertEquals(0, s.snapshotDifferences(), "a midnight snapshot of an unchanged book changes nothing");
                assertEquals(120, s.snapshotOrders());
                assertTrue(s.tradesWithoutSide() > 0 && trades > 300);
            }
        }
        System.out.printf("importer: %,d books compared%n", compared);
        assertTrue(compared > 30_000);
    }

    /** The order from Databento's own tutorial: 14 contracts filled as 7, 1, 1, 1, 1 and 3. */
    @Test
    void followsAnOrderThroughItsFills() throws IOException {
        String rows = OPEN + (T0 + 10) + ",0,160,1,7,T,B,6000250000000,7,0,0,0,0,0\n"
                + (T0 + 10) + ",0,160,1,7,F,A,6000250000000,7,0,12,0,0,0\n"
                + (T0 + 60) + ",0,160,1,7,M,A,6000250000000,7,0,12,128,0,0\n"
                + (T0 + 70) + ",0,160,1,7,T,B,6000250000000,7,0,0,0,0,0\n"
                + (T0 + 70) + ",0,160,1,7,F,A,6000250000000,7,0,12,0,0,0\n"
                + (T0 + 95) + ",0,160,1,7,C,A,6000250000000,7,0,12,128,0,0\n";
        assertEquals(List.of(new Clear(T0), new Add(T0, 11, Side.BUY, 24_000, 5), new Add(T0, 12, Side.SELL, 24_001, 14),
                new Trade(T0 + 60, Side.BUY, 24_001, 7), new Modify(T0 + 60, 12, 24_001, 7),
                new Trade(T0 + 95, Side.BUY, 24_001, 7), new Delete(T0 + 95, 12)), read(rows));
    }

    @Test
    void laterSnapshotOnlyCorrectsWhatIsDifferent() throws IOException {
        long t = T0 + 1_000;
        String rows = OPEN + t + ",0,160,1,7,R,N,,0,0,0,40,0,0\n"
                + t + ",0,160,1,7,A,B,6000000000000,5,0,11,40,0,0\n"    // the same
                + t + ",0,160,1,7,A,B,5999750000000,2,0,13,168,0,0\n";  // 12 has gone, 13 is new
        List<RealMarketEvent> out = read(rows);
        assertEquals(List.of(new Delete(t, 12), new Add(t, 13, Side.BUY, 23_999, 2)), out.subList(3, out.size()));
    }

    @Test
    void channelResetDoesClearTheBook() throws IOException {
        List<RealMarketEvent> out = read(OPEN + (T0 + 5) + ",0,160,1,7,R,N,,0,0,0,128,0,0\n");
        assertEquals(new Clear(T0 + 5), out.get(3));
    }

    @Test
    void contradictoryRecordsAreCountedAndRepaired() throws IOException {
        String rows = OPEN + (T0 + 1) + ",0,160,1,7,C,B,6000000000000,1,0,999,128,0,0\n"   // cancel of an unknown order
                + (T0 + 2) + ",0,160,1,7,M,B,5999750000000,4,0,998,132,0,0\n"              // modify of one: treated as new
                + (T0 + 3) + ",0,160,1,7,A,B,5999750000000,6,0,11,128,0,0\n";              // id already resting: replaced
        try (DatabentoMboReader r = new DatabentoMboReader(file(rows), ES)) {
            L3Book book = new L3Book();
            for (DatabentoMboReader.Group g = r.next(); g != null; g = r.next()) g.events().forEach(book::apply);
            assertEquals("23999:998x4 11x6 |24001:12x14 |", describe(book));
            assertEquals(3, r.stats().anomalies());
            assertEquals(1, r.stats().gapWarnings());
        }
    }

    @Test
    void eventCutOffByTheEndOfTheFileIsLeftOut() throws IOException {
        String rows = OPEN + (T0 + 10) + ",0,160,1,7,T,B,6000250000000,7,0,0,0,0,0\n";
        assertEquals(3, read(rows).size());
        // An empty opening book has no usable time of its own, so it joins the next event.
        String empty = "18446744073709551615,0,160,1,7,R,N,9223372036854775807,0,0,0,168,0,0\n"
                + (T0 + 9) + ",0,160,1,7,A,B,6000000000000,5,0,11,128,0,0\n";
        assertEquals(List.of(new Clear(T0 + 9), new Add(T0 + 9, 11, Side.BUY, 24_000, 5)), read(empty));
    }

    @Test
    void unusableFilesAreRefusedWithAReason() throws IOException {
        String add = (T0 + 5) + ",0,160,1,7,A,B,6000000000000,5,0,21,128,0,0\n";
        assertTrue(problem(add).contains("00:00 UTC"));
        assertTrue(problem(OPEN + add.replace(",7,A", ",8,A")).contains("second instrument"));
        assertTrue(problem(OPEN + add.replace("6000000000000", "6000010000000")).contains("Is this file really ES"));
        assertTrue(problem(OPEN + add.replace(String.valueOf(T0 + 5), String.valueOf(T0 - 5))).contains("backwards"));
        assertTrue(problem(OPEN + add.replace("6000000000000", "6000.000000000")).contains("pretty_px"));
        assertTrue(problem(OPEN + "1765756800,0,160").contains("incomplete"));
        assertTrue(problem(OPEN + add.replace(",128,", ",192,")).contains("mbo schema"));
        assertTrue(problem(OPEN + add.replace(",A,B,", ",X,B,")).contains("line 5"));
        Path trades = Files.writeString(dir.resolve("t.csv"), "ts_recv,price\n1,2\n");
        assertThrows(MarketDataFormatException.class, () -> new DatabentoMboReader(trades, ES));
    }

    @Test
    void filesMergeInTimeOrderWithoutSplittingEvents() throws IOException {
        Path a = Files.writeString(dir.resolve("a.csv"), new FakeExchange(250_000_000L, 7, 1).run(500, 20_000).csv);
        Path b = Files.writeString(dir.resolve("b.csv"), new FakeExchange(10_000_000L, 8, 2).run(500, 7_000).csv);
        try (DatabentoMboReader es = new DatabentoMboReader(a, ES); DatabentoMboReader cl = new DatabentoMboReader(b, CL)) {
            long last = 0, switchesAtOneTime = 0;
            InstrumentSpec previous = null;
            int n = 0;
            for (MarketEvent e : new MergedMarketData(List.of(es, cl))) {
                assertTrue(e.event().tsNanos() >= last);
                if (e.event().tsNanos() == last && e.instrument() != previous) switchesAtOneTime++;
                last = e.event().tsNanos();
                previous = e.instrument();
                n++;
            }
            assertTrue(n > 900);
            assertEquals(1, switchesAtOneTime, "only the two opening books share a time");
            assertEquals(0, es.stats().anomalies() + cl.stats().anomalies());
        }
        assertEquals(50_000, EUR_USD.tickSize().movePointRight(9).longValueExact());
    }
}

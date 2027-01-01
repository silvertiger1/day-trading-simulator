package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpreadReportTest {

    static final long SECOND = 1_000_000_000L;

    @Test
    void weighsSpreadsByHowLongTheyLast() {
        SpreadReport r = new SpreadReport(new MarkRules(4, 3 * SECOND));
        r.accept(new RealMarketEvent.Add(0, 1, Side.BUY, 100, 1));
        r.accept(new RealMarketEvent.Add(0, 2, Side.SELL, 101, 1));     // 1 tick for 60s. Half a book at time 0 isn't a gap
        r.accept(new RealMarketEvent.Modify(60 * SECOND, 1, 90, 1));    // 11 ticks for 1s
        r.accept(new RealMarketEvent.Modify(61 * SECOND, 1, 99, 1));    // 2 ticks for 29s
        r.accept(new RealMarketEvent.Delete(90 * SECOND, 1));           // nobody bidding for 4s
        r.accept(new RealMarketEvent.Add(94 * SECOND, 3, Side.BUY, 80, 1)); // then 21 ticks for 6s: one spell of 10s
        r.accept(new RealMarketEvent.Trade(100 * SECOND, Side.BUY, 101, 1));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        r.print(ES, new PrintStream(out, true));
        String s = out.toString();
        assertTrue(s.contains("  1 tick  or less   60.0000%") && s.contains("  2 ticks or less   89.0000%"), s);
        assertTrue(s.contains("one side missing or crossed: 4.0000%"), s);
        assertTrue(s.contains("happened 2 times, the longest for 10.000s"), s);
        assertTrue(s.contains("closing price was used: 1 times"), s);
    }
}

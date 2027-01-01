package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import java.io.PrintStream;
import java.util.Locale;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Measures the spread over time, to check the {@link MarkRules} against a real market. Time is what counts, not the number
 * of updates: a spread that lasts a microsecond matters less than one that lasts a minute.
 */
final class SpreadReport implements Consumer<RealMarketEvent> {

    private static final long MISSING = Long.MAX_VALUE; // nobody on one side, or the sides cross

    private final MarkRules rules;
    private final L3Book book = new L3Book();
    private final TreeMap<Long, Long> nanosAt = new TreeMap<>(); // spread in ticks -> how long in all
    private long ts = Long.MIN_VALUE, doubtfulSince = Long.MIN_VALUE, longest, spells, outlasted;

    SpreadReport(MarkRules rules) { this.rules = rules; }

    @Override public void accept(RealMarketEvent e) {
        if (ts != Long.MIN_VALUE && e.tsNanos() > ts) instantLasted(e.tsNanos());
        ts = e.tsNanos();
        book.apply(e);
    }

    /** The book is complete as it stood at {@code ts}, and stayed so until {@code until}. */
    private void instantLasted(long until) {
        Long bid = book.bestPrice(Side.BUY), ask = book.bestPrice(Side.SELL);
        long spread = bid == null || ask == null || bid >= ask ? MISSING : ask - bid;
        nanosAt.merge(spread, until - ts, Long::sum);
        if (spread <= rules.maxSpreadTicks()) {
            doubtfulSince = Long.MIN_VALUE;
            return;
        }
        if (doubtfulSince == Long.MIN_VALUE) {
            doubtfulSince = ts;
            spells++;
        }
        long before = ts - doubtfulSince, after = until - doubtfulSince;
        longest = Math.max(longest, after);
        if (before < rules.holdNanos() && after >= rules.holdNanos()) outlasted++;
    }

    void print(InstrumentSpec instrument, PrintStream out) {
        double all = nanosAt.values().stream().mapToLong(Long::longValue).sum();
        if (all == 0) {
            out.println("There is no " + instrument.symbol() + " in this data set");
            return;
        }
        out.printf(Locale.ROOT, "%s spread over %.1f minutes%n", instrument.symbol(), all / 60e9);
        double soFar = 0;
        int lines = 0;
        for (var e : nanosAt.entrySet()) {
            if (e.getKey() == MISSING || lines++ == 12) break;
            soFar += e.getValue();
            out.printf(Locale.ROOT, "  %3d tick%s or less  %8.4f%% of the time%n", e.getKey(), e.getKey() == 1 ? " " : "s", 100 * soFar / all);
        }
        if (nanosAt.lastKey() != MISSING) out.printf(Locale.ROOT, "  widest: %d ticks%n", nanosAt.lastKey());
        else out.printf(Locale.ROOT, "  one side missing or crossed: %.4f%% of the time%n", 100 * nanosAt.get(MISSING) / all);
        out.printf(Locale.ROOT, "Rules: over %d ticks isn't trusted, and the last good price is held for %.1fs%n", rules.maxSpreadTicks(), rules.holdNanos() / 1e9);
        out.printf(Locale.ROOT, "  that happened %,d times, the longest for %.3fs%n", spells, longest / 1e9);
        out.printf(Locale.ROOT, "  outlasted the hold, so the closing price was used: %,d times%n", outlasted);
    }
}

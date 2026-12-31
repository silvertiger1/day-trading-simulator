package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.account.AccountSnapshot;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.OrderStatus;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.BookView;
import com.silvertiger.tradesim.matching.market.PriceLevel;
import com.silvertiger.tradesim.persistence.SimulationRun;

import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Measures what waiting in a queue is like. Every five seconds of market time it joins the best bid or the best offer,
 * in turn, with one contract, and gives up after a minute. Joining by the clock matters: joining whenever the last order
 * filled would pick out moments just after a trade, when queues are unusual.
 *
 * <p>Several orders can be waiting at once, and one can stand behind another. That adds a contract or so to a wait.
 * It isn't a strategy worth trading.
 */
final class QueueDemo {

    private static final long EVERY = 5_000_000_000L;
    private static final long PATIENCE = 60_000_000_000L;
    private static final int LINES = 12;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private record Waiting(SimOrder order, long since, long ahead) { }

    private final SimulationRun run;
    private final InstrumentSpec instrument;
    private final PrintStream out;

    long instants, crossedInstants, joined, filled, gaveUp, cutOff;
    private final List<Waiting> waiting = new ArrayList<>();
    private final List<Long> aheadAtJoin = new ArrayList<>(), waits = new ArrayList<>();
    private int printed;

    QueueDemo(SimulationRun run, InstrumentSpec instrument, PrintStream out) {
        this.run = run;
        this.instrument = instrument;
        this.out = out;
    }

    void play() throws SQLException {
        BookView book = run.book(instrument);
        long nextJoin = Long.MIN_VALUE;
        Side side = Side.BUY;
        while (run.stepInstant() > 0) {
            instants++;
            Long bid = best(book, Side.BUY), ask = best(book, Side.SELL);
            if (bid != null && ask != null && bid >= ask) crossedInstants++;
            checkWaiting();
            if (run.clock() >= nextJoin && bid != null && ask != null && bid < ask) {
                nextJoin = nextJoin == Long.MIN_VALUE ? run.clock() + EVERY : nextJoin + EVERY;
                while (nextJoin <= run.clock()) nextJoin += EVERY; // a quiet spell longer than five seconds
                SimOrder o = SimOrder.limit(run.nextOrderId(), run.accountId(), side, 1, side == Side.BUY ? bid : ask);
                if (!run.submit(instrument, o)) throw new IllegalStateException("order refused: " + o.statusReason());
                long ahead = run.session(instrument).queueAheadQty(o.id()).orElse(0L);
                waiting.add(new Waiting(o, run.clock(), ahead));
                aheadAtJoin.add(ahead);
                joined++;
                side = side.opposite();
            }
        }
        checkWaiting();
        cutOff = waiting.size(); // the data ended before we knew
        run.finish();
        run.save();
        summary();
    }

    private void checkWaiting() {
        for (Iterator<Waiting> it = waiting.iterator(); it.hasNext(); ) {
            Waiting w = it.next();
            long waited = run.clock() - w.since();
            if (w.order().status() == OrderStatus.FILLED) {
                filled++;
                waits.add(waited);
                line("%s  filled  %-4s 1 @ %s after %.1fs, %d were ahead", w, waited);
            } else if (w.order().status().isTerminal()) {
                cutOff++; // the book was reset
            } else if (waited > PATIENCE) {
                run.cancel(w.order().id());
                gaveUp++;
                line("%s  gave up %-4s 1 @ %s after %.1fs, %d were ahead", w, waited);
            } else {
                continue;
            }
            it.remove();
        }
    }

    private void line(String format, Waiting w, long waited) {
        if (printed++ < LINES) {
            out.printf(Locale.ROOT, "  " + format + "%n", TIME.format(Instant.ofEpochSecond(0, run.clock())), w.order().side(),
                    instrument.toPrice(w.order().limitPrice()), waited / 1e9, w.ahead());
        } else if (printed == LINES + 1) {
            out.println("  ...");
        }
    }

    private void summary() {
        AccountSnapshot a = run.snapshot();
        out.printf(Locale.ROOT, "Orders: %,d joined the queue, %,d filled, %,d gave up after a minute, %,d were cut off%n", joined, filled, gaveUp, cutOff);
        out.printf(Locale.ROOT, "Typical queue ahead on joining: %,d contracts%n", median(aheadAtJoin));
        // Orders that gave up count as waiting longer than a minute. Leaving them out would make waits look short.
        List<Long> all = new ArrayList<>(waits);
        for (int i = 0; i < gaveUp; i++) all.add(Long.MAX_VALUE);
        if (!all.isEmpty()) {
            long typical = median(all);
            out.printf(Locale.ROOT, "Filled within a minute: %.0f%%. Typical wait: %s%n", 100.0 * filled / all.size(),
                    typical == Long.MAX_VALUE ? "more than a minute" : String.format(Locale.ROOT, "%.1fs", typical / 1e9));
        }
        out.printf(Locale.ROOT, "Trading P&L $%,.2f, fees $%,.2f%n", (a.realizedPnlCents() + a.unrealizedPnlCents()) / 100.0, a.feesCents() / 100.0);
        out.printf(Locale.ROOT, "Book check: bid at or above offer in %,d of %,d instants%n", crossedInstants, instants);
    }

    private static long median(List<Long> values) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    private static Long best(BookView book, Side side) {
        Iterator<PriceLevel> it = book.levelsFromBest(side);
        return it.hasNext() ? it.next().priceTicks() : null;
    }
}

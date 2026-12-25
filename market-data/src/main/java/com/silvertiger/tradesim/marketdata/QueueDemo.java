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
 * Shows what waiting in a queue is like: joins the best bid with one contract, then the best offer to get out, over and
 * over, giving up on an order after a minute. It demonstrates the fills; it isn't a strategy worth trading.
 */
final class QueueDemo {

    private static final long PATIENCE = 60_000_000_000L;
    private static final int LINES = 12;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private final SimulationRun run;
    private final InstrumentSpec instrument;
    private final PrintStream out;

    long instants, crossedInstants, joined, filled, gaveUp;
    private final List<Long> aheadAtJoin = new ArrayList<>(), waits = new ArrayList<>();
    private int printed;

    QueueDemo(SimulationRun run, InstrumentSpec instrument, PrintStream out) {
        this.run = run;
        this.instrument = instrument;
        this.out = out;
    }

    void play() throws SQLException {
        BookView book = run.book(instrument);
        SimOrder order = null;
        long sentAt = 0, ahead = 0;
        while (run.stepInstant() > 0) {
            instants++;
            Long bid = best(book, Side.BUY), ask = best(book, Side.SELL);
            if (bid != null && ask != null && bid >= ask) crossedInstants++;

            if (order != null && order.status() == OrderStatus.FILLED) {
                filled++;
                waits.add(run.clock() - sentAt);
                line("%s  filled  %-4s 1 @ %s after %.1fs, %d were ahead", order, ahead, run.clock() - sentAt);
                order = null;
            } else if (order != null && !order.status().isTerminal() && run.clock() - sentAt > PATIENCE) {
                run.cancel(order.id());
                gaveUp++;
                line("%s  gave up %-4s 1 @ %s after %.1fs, %d were ahead", order, ahead, run.clock() - sentAt);
                order = null;
            } else if (order != null && order.status().isTerminal()) {
                order = null;
            }
            if (order == null && bid != null && ask != null && bid < ask) {
                Side side = run.session(instrument).positionQty() > 0 ? Side.SELL : Side.BUY;
                SimOrder next = SimOrder.limit(run.nextOrderId(), run.accountId(), side, 1, side == Side.BUY ? bid : ask);
                if (!run.submit(instrument, next)) {
                    out.println("  stopped trading: " + next.statusReason());
                    break;
                }
                order = next;
                sentAt = run.clock();
                ahead = run.session(instrument).queueAheadQty(next.id()).orElse(0L);
                joined++;
                aheadAtJoin.add(ahead);
            }
        }
        while (run.stepInstant() > 0) instants++;
        run.finish();
        run.save();
        summary();
    }

    private void line(String format, SimOrder o, long ahead, long waited) {
        if (printed++ < LINES) {
            out.printf(Locale.ROOT, "  " + format + "%n", TIME.format(Instant.ofEpochSecond(0, run.clock())), o.side(),
                    instrument.toPrice(o.limitPrice()), waited / 1e9, ahead);
        } else if (printed == LINES + 1) {
            out.println("  ...");
        }
    }

    private void summary() {
        AccountSnapshot a = run.snapshot();
        out.printf(Locale.ROOT, "Orders: %,d joined the queue, %,d filled, %,d gave up after a minute%n", joined, filled, gaveUp);
        out.printf(Locale.ROOT, "Typical queue ahead on joining: %,d contracts. Typical wait when filled: %.1fs%n",
                median(aheadAtJoin), median(waits) / 1e9);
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

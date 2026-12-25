package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads one instrument's Databento {@code mbo} CSV and turns it into engine events, one whole market event at a time.
 *
 * <p>How Databento's records map onto the engine:
 * <ul>
 *   <li><b>One event, one timestamp.</b> A single trade can arrive as several records microseconds apart, and in between
 *       the book still shows orders that have already traded. Records are held until the one flagged F_LAST, and all
 *       get its receive time. Nothing in the simulator can act on a half-updated book, or see it early.</li>
 *   <li><b>Trades first.</b> Within an event, trades come out before the book changes they caused, as the engine needs.</li>
 *   <li><b>Trade</b> becomes a print. <b>Fill</b> is skipped: it repeats the trade from the resting order's side, and a
 *       cancel or modify follows with the change to the book.</li>
 *   <li><b>Cancel</b> carries the quantity removed, not the quantity left, so orders are tracked here.</li>
 *   <li><b>Midnight snapshots.</b> The first one builds the book. Later ones are compared with the book and only the
 *       differences come out, because clearing it would cost every waiting simulated order its place.</li>
 * </ul>
 */
public final class DatabentoMboReader implements Closeable {

    private static final int F_LAST = 128, F_TOB = 64, F_SNAPSHOT = 32, F_MBP = 16, F_BAD_TS_RECV = 8, F_MAYBE_BAD_BOOK = 4;
    private static final String UNDEFINED_TS = "18446744073709551615";
    private static final String UNDEFINED_PRICE = "9223372036854775807";
    private static final List<String> COLUMNS = List.of("ts_recv", "instrument_id", "action", "side", "price", "size", "order_id", "flags");

    /** One market event: everything in {@code events} shares {@code ts}. */
    record Group(long ts, List<RealMarketEvent> events) { }

    private record Rec(char action, Side side, long price, boolean pricePresent, long size, long orderId, int flags) { }

    private static final class Resting {
        final Side side;
        long price;
        long size;

        Resting(Side side, long price, long size) {
            this.side = side;
            this.price = price;
            this.size = size;
        }
    }

    private final InstrumentSpec instrument;
    private final long tickNanos; // one tick in Databento's price unit, 0.000000001
    private final Path file;
    private final BufferedReader in;
    private final int[] column = new int[COLUMNS.size()];
    private final int columnCount;
    private final ImportStats stats = new ImportStats();
    private final Map<Long, Resting> book = new HashMap<>();
    private final List<Rec> pending = new ArrayList<>();

    private long line = 1;
    private String venueInstrumentId;
    private boolean started;
    private long groupTs = Long.MIN_VALUE; // latest usable time in the group being collected
    private long lastTs = Long.MIN_VALUE;

    public DatabentoMboReader(Path file, InstrumentSpec instrument) throws IOException {
        this.file = file;
        this.instrument = instrument;
        this.tickNanos = instrument.tickSize().multiply(BigDecimal.valueOf(1_000_000_000L)).longValueExact();
        this.in = Files.newBufferedReader(file);
        try {
            String header = in.readLine();
            List<String> names = header == null ? List.of() : List.of(header.strip().split(","));
            for (int i = 0; i < column.length; i++) {
                column[i] = names.indexOf(COLUMNS.get(i));
                if (column[i] < 0) throw bad("no \"" + COLUMNS.get(i) + "\" column. This needs Databento's mbo schema as CSV with a header");
            }
            columnCount = names.size();
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    public InstrumentSpec instrument() { return instrument; }

    public ImportStats stats() { return stats; }

    @Override public void close() throws IOException { in.close(); }

    /** The next market event that changes something, or null at the end of the file. */
    Group next() throws IOException {
        String text;
        while ((text = in.readLine()) != null) {
            line++;
            if (text.isBlank()) continue;
            Rec r = parse(text);
            stats.records++;
            pending.add(r);
            if ((r.flags() & F_LAST) == 0) continue;
            if (groupTs == Long.MIN_VALUE && lastTs == Long.MIN_VALUE) continue; // no usable time yet: join the next event
            List<RealMarketEvent> out = translate(Math.max(groupTs, lastTs));
            if (!out.isEmpty()) return new Group(lastTs, out);
        }
        stats.droppedAtEnd = pending.size(); // the time range cut an event in half
        pending.clear();
        return null;
    }

    // ======================================================================================
    // Parsing
    // ======================================================================================

    private Rec parse(String text) {
        String[] f = text.split(",", -1);
        if (f.length != columnCount) throw bad("expected " + columnCount + " values but found " + f.length + ". The download may be incomplete");
        String tsText = f[column[0]], id = f[column[1]], action = f[column[2]], side = f[column[3]], price = f[column[4]];
        if (tsText.indexOf('T') >= 0 || price.indexOf('.') >= 0) {
            throw bad("times and prices must be raw numbers. Download again without pretty_ts and pretty_px");
        }
        if (venueInstrumentId == null) venueInstrumentId = id;
        if (!venueInstrumentId.equals(id)) {
            throw bad("a second instrument (" + id + " as well as " + venueInstrumentId + "). Use one file per contract");
        }
        try {
            int flags = Integer.parseInt(f[column[7]]);
            if ((flags & (F_TOB | F_MBP)) != 0) throw bad("this is price-level data, not individual orders. Use the mbo schema");
            if ((flags & F_MAYBE_BAD_BOOK) != 0) stats.gapWarnings++;
            if (!tsText.equals(UNDEFINED_TS)) {
                long ts = Long.parseLong(tsText);
                if (ts < Math.max(lastTs, groupTs) && (flags & F_BAD_TS_RECV) == 0) throw bad("time goes backwards. The file must be in its original order");
                groupTs = Math.max(groupTs, ts);
            }
            if (action.length() != 1) throw bad("unknown action \"" + action + "\"");
            char a = action.charAt(0);
            boolean hasPrice = !price.isEmpty() && !price.equals(UNDEFINED_PRICE);
            if (!started) {
                if (a != 'R' && (flags & F_SNAPSHOT) == 0) {
                    throw bad("the file doesn't start with a full order book, so queue positions would be wrong. "
                            + "Databento supplies the book at 00:00 UTC, Monday to Friday, so start the download there");
                }
                started = true;
            }
            return new Rec(a, side(side), hasPrice && a != 'R' ? toTicks(Long.parseLong(price)) : 0, hasPrice,
                    Long.parseLong(f[column[5]]), Long.parseUnsignedLong(f[column[6]]), flags);
        } catch (NumberFormatException e) {
            throw bad("not a number: " + e.getMessage());
        }
    }

    private Side side(String s) {
        return switch (s) {
            case "B" -> Side.BUY;
            case "A" -> Side.SELL;
            case "N" -> null;
            default -> throw bad("unknown side \"" + s + "\"");
        };
    }

    private long toTicks(long price) {
        if (price % tickNanos != 0) {
            throw bad("price " + BigDecimal.valueOf(price, 9).stripTrailingZeros().toPlainString() + " is not a multiple of "
                    + instrument.symbol() + "'s tick of " + instrument.tickSize().toPlainString() + ". Is this file really " + instrument.symbol() + "?");
        }
        return price / tickNanos;
    }

    private MarketDataFormatException bad(String message) {
        return new MarketDataFormatException(file.getFileName() + " line " + line + ": " + message);
    }

    // ======================================================================================
    // Translation
    // ======================================================================================

    private List<RealMarketEvent> translate(long ts) {
        if (stats.marketEvents++ == 0) stats.firstTs = ts;
        lastTs = stats.lastTs = ts;
        groupTs = Long.MIN_VALUE;

        List<RealMarketEvent> out = new ArrayList<>();
        for (Rec r : pending) {
            if (r.action() != 'T') continue;
            if (!r.pricePresent() || r.size() <= 0) {
                stats.anomalies++;
                continue;
            }
            stats.trades++;
            if (r.side() == null) stats.tradesWithoutSide++;
            out.add(new RealMarketEvent.Trade(ts, r.side(), r.price(), r.size()));
        }
        for (int i = 0; i < pending.size(); i++) {
            Rec r = pending.get(i);
            boolean snapshot = (r.flags() & F_SNAPSHOT) != 0;
            if (snapshot && (r.action() == 'R' || r.action() == 'A')) {
                int end = i;
                while (end < pending.size() && (pending.get(end).flags() & F_SNAPSHOT) != 0) end++;
                applySnapshot(pending.subList(i, end), ts, out);
                i = end - 1;
                continue;
            }
            switch (r.action()) {
                case 'A' -> add(r, ts, out);
                case 'C' -> cancel(r, ts, out);
                case 'M' -> modify(r, ts, out);
                case 'R' -> {
                    book.clear();
                    out.add(new RealMarketEvent.Clear(ts));
                }
                case 'T', 'F', 'N' -> { }
                default -> throw bad("unknown action \"" + r.action() + "\"");
            }
        }
        pending.clear();
        return out;
    }

    private void add(Rec r, long ts, List<RealMarketEvent> out) {
        if (r.side() == null || !r.pricePresent() || r.size() <= 0) {
            stats.anomalies++;
            return;
        }
        if (book.put(r.orderId(), new Resting(r.side(), r.price(), r.size())) != null) { // id already resting: replace it
            stats.anomalies++;
            out.add(new RealMarketEvent.Delete(ts, r.orderId()));
        }
        out.add(new RealMarketEvent.Add(ts, r.orderId(), r.side(), r.price(), r.size()));
    }

    private void cancel(Rec r, long ts, List<RealMarketEvent> out) {
        Resting o = book.get(r.orderId());
        if (o == null || r.size() <= 0 || r.size() > o.size) stats.anomalies++;
        if (o == null || r.size() <= 0) return;
        o.size -= r.size();
        if (o.size <= 0) {
            book.remove(r.orderId());
            out.add(new RealMarketEvent.Delete(ts, r.orderId()));
        } else {
            out.add(new RealMarketEvent.Modify(ts, r.orderId(), o.price, o.size));
        }
    }

    private void modify(Rec r, long ts, List<RealMarketEvent> out) {
        Resting o = book.get(r.orderId());
        if (o == null || r.side() != o.side || !r.pricePresent() || r.size() <= 0) {
            stats.anomalies++;
            if (o == null) add(r, ts, out); // Databento's own example book treats this as a new order
            return;
        }
        o.price = r.price();
        o.size = r.size();
        out.add(new RealMarketEvent.Modify(ts, r.orderId(), o.price, o.size));
    }

    private void applySnapshot(List<Rec> records, long ts, List<RealMarketEvent> out) {
        Map<Long, Rec> orders = new LinkedHashMap<>(); // in queue order
        for (Rec r : records) {
            if (r.action() == 'A' && r.side() != null && r.pricePresent() && r.size() > 0) orders.put(r.orderId(), r);
        }
        if (book.isEmpty() && stats.snapshotOrders == 0) { // the opening book
            stats.snapshotOrders = orders.size();
            out.add(new RealMarketEvent.Clear(ts));
            for (Rec r : orders.values()) add(r, ts, out);
            return;
        }
        int before = out.size();
        for (Long id : List.copyOf(book.keySet())) {
            Rec r = orders.get(id);
            if (r == null || r.side() != book.get(id).side) {
                book.remove(id);
                out.add(new RealMarketEvent.Delete(ts, id));
            }
        }
        for (Rec r : orders.values()) {
            Resting o = book.get(r.orderId());
            if (o == null) {
                add(r, ts, out);
            } else if (o.price != r.price() || o.size != r.size()) {
                modify(r, ts, out);
            }
        }
        stats.snapshotDifferences += out.size() - before;
    }
}

package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.matching.Side;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * A small exchange that keeps its own book and describes everything it does in Databento's mbo CSV format, following
 * their documented rules. It shares no code with the reader, so the two books can be compared.
 */
final class FakeExchange {
    static final String HEADER = "ts_recv,ts_event,rtype,publisher_id,instrument_id,action,side,price,size,channel_id,order_id,flags,ts_in_delta,sequence";
    static final int LAST = 128, SNAPSHOT = 32, BAD_TS = 8;
    static final long MIDNIGHT = 1_765_756_800_000_000_000L; // 2025-12-15T00:00Z, a Monday

    static final class Order {
        final long id;
        final Side side;
        long price, size;
        Order(long id, Side side, long price, long size) { this.id = id; this.side = side; this.price = price; this.size = size; }
    }

    final StringBuilder csv = new StringBuilder(HEADER).append('\n');
    /** The book after each event, by the event's final receive time. */
    final Map<Long, String> bookAt = new LinkedHashMap<>();
    long trades, tradedQty;

    private final long tickNanos, instrumentId;
    private final SplittableRandom rng;
    private final TreeMap<Long, List<Order>> bids = new TreeMap<>(java.util.Comparator.reverseOrder()), asks = new TreeMap<>();
    private final List<Order> all = new ArrayList<>();
    private long ts = MIDNIGHT, nextId;

    FakeExchange(long tickNanos, long instrumentId, long seed) {
        this.tickNanos = tickNanos;
        this.instrumentId = instrumentId;
        this.rng = new SplittableRandom(seed);
        this.nextId = 6_000_000_000_000L + seed * 1_000_000;
    }

    FakeExchange run(int events, long middle) {
        for (int i = 0; i < 60; i++) {
            rest(new Order(nextId++, Side.BUY, middle - 1 - rng.nextInt(15), 1 + rng.nextInt(9)));
            rest(new Order(nextId++, Side.SELL, middle + 1 + rng.nextInt(15), 1 + rng.nextInt(9)));
        }
        snapshot(ts);
        for (int i = 0; i < events; i++) {
            ts += 1 + rng.nextInt(50_000_000);
            switch (rng.nextInt(10)) {
                case 0, 1, 2, 3 -> add();
                case 4, 5 -> cancel();
                case 6, 7 -> modify();
                case 8 -> aggress();
                default -> { if (rng.nextInt(4) == 0) none(); else add(); }
            }
            if (i == events / 2) snapshot(ts += 1_000); // the next midnight, with everyone still in the queue
        }
        return this;
    }

    // --- what the exchange does -----------------------------------------------------------

    private void add() {
        boolean buy = rng.nextBoolean();
        long bid = bids.firstKey(), ask = asks.firstKey();
        long price = buy ? Math.min(ask - 1, bid + 1 - rng.nextInt(6)) : Math.max(bid + 1, ask - 1 + rng.nextInt(6));
        Order o = new Order(nextId++, buy ? Side.BUY : Side.SELL, price, 1 + rng.nextInt(12));
        rest(o);
        record('A', o.side, price, o.size, o.id, LAST);
        remember();
    }

    private void cancel() {
        Order o = pick();
        if (o == null) return;
        long removed = rng.nextInt(3) == 0 ? 1 + rng.nextLong(o.size) : o.size; // sometimes only part of it
        record('C', o.side, o.price, removed, o.id, LAST);
        o.size -= removed;
        if (o.size == 0) leave(o);
        remember();
    }

    private void modify() {
        Order o = pick();
        if (o == null) return;
        long price = o.price, size = 1 + rng.nextInt(12);
        if (rng.nextInt(3) == 0) price += o.side == Side.BUY ? -1 : 1;
        boolean losesPlace = price != o.price || size > o.size;
        if (losesPlace) leave(o);
        o.price = price;
        o.size = size;
        if (losesPlace) rest(o);
        record('M', o.side, price, size, o.id, LAST);
        remember();
    }

    /** One incoming order: a trade, a fill for each order it hits, then the book changes, spread over time. */
    private void aggress() {
        Side side = rng.nextBoolean() ? Side.BUY : Side.SELL;
        TreeMap<Long, List<Order>> book = side == Side.BUY ? asks : bids;
        List<Order> level = book.firstEntry().getValue();
        long price = book.firstKey(), qty = Math.min(1 + rng.nextInt(20), level.stream().mapToLong(o -> o.size).sum());
        if (depth(book) <= 3) return;
        boolean implied = rng.nextInt(8) == 0;
        record('T', implied ? null : side, price, qty, 0, 0);
        trades++;
        tradedQty += qty;
        List<long[]> hit = new ArrayList<>();
        long left = qty;
        for (Order o : List.copyOf(level)) {
            if (left == 0) break;
            long q = Math.min(left, o.size);
            left -= q;
            record('F', o.side, price, q, o.id, 0);
            hit.add(new long[] {o.id, q});
        }
        for (int i = 0; i < hit.size(); i++) {
            ts += rng.nextInt(60_000);
            long id = hit.get(i)[0], q = hit.get(i)[1];
            Order o = all.stream().filter(x -> x.id == id).findFirst().orElseThrow();
            int flags = i == hit.size() - 1 ? LAST : 0;
            if (q == o.size) {
                record('C', o.side, price, q, id, flags);
                leave(o);
            } else {
                o.size -= q;
                record('M', o.side, price, o.size, id, flags);
            }
        }
        remember();
    }

    private void none() { record('N', null, null, 0, 0, LAST); }

    private void snapshot(long at) {
        ts = at;
        record('R', null, null, 0, 0, SNAPSHOT | BAD_TS);
        List<Order> inPriority = new ArrayList<>();
        bids.values().forEach(inPriority::addAll);
        asks.values().forEach(inPriority::addAll);
        for (int i = 0; i < inPriority.size(); i++) {
            Order o = inPriority.get(i);
            record('A', o.side, o.price, o.size, o.id, SNAPSHOT | BAD_TS | (i == inPriority.size() - 1 ? LAST : 0));
        }
        remember();
    }

    // --- bookkeeping ----------------------------------------------------------------------

    private void record(char action, Side side, Long price, long size, long id, int flags) {
        line(ts, action, side, price == null ? "" : Long.toString(price * tickNanos), size, id, flags);
    }

    void line(long tsRecv, char action, Side side, String price, long size, long id, int flags) {
        csv.append(tsRecv).append(',').append(tsRecv - 1_000).append(",160,1,").append(instrumentId).append(',').append(action).append(',')
                .append(side == null ? "N" : side == Side.BUY ? "B" : "A").append(',').append(price).append(',').append(size).append(",0,")
                .append(id).append(',').append(flags).append(",900,1\n");
    }

    private Order pick() {
        Order o = all.get(rng.nextInt(all.size()));
        TreeMap<Long, List<Order>> book = o.side == Side.BUY ? bids : asks;
        return depth(book) <= 3 ? null : o;
    }

    private static int depth(TreeMap<Long, List<Order>> book) { return book.size(); }

    private void rest(Order o) {
        (o.side == Side.BUY ? bids : asks).computeIfAbsent(o.price, p -> new ArrayList<>()).add(o);
        all.add(o);
    }

    private void leave(Order o) {
        TreeMap<Long, List<Order>> book = o.side == Side.BUY ? bids : asks;
        book.get(o.price).remove(o);
        if (book.get(o.price).isEmpty()) book.remove(o.price);
        all.remove(o);
    }

    private void remember() { bookAt.put(ts, describe()); }

    /** Every order at every price, in queue order. */
    String describe() {
        StringBuilder s = new StringBuilder();
        for (TreeMap<Long, List<Order>> book : List.of(bids, asks)) {
            book.forEach((price, orders) -> {
                s.append(price).append(':');
                orders.forEach(o -> s.append(o.id).append('x').append(o.size).append(' '));
            });
            s.append('|');
        }
        return s.toString();
    }
}

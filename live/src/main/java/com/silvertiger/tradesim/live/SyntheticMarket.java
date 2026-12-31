package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.persistence.MarketEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Invents an order-by-order market to practise on: a two-sided book with queues, trades that eat them from the front,
 * and a price that wanders. It is no model of a real market and says nothing about how one would behave.
 *
 * <p>The same seed always gives the same market.
 */
final class SyntheticMarket {

    private static final int ORDERS_A_SIDE = 170;
    private static final int DEPTH = 14;

    private static final class Resting {
        final long id;
        final Side side;
        final long price;
        long qty;
        int slot; // where it is in `all`, so removing it is quick

        Resting(long id, Side side, long price, long qty) {
            this.id = id;
            this.side = side;
            this.price = price;
            this.qty = qty;
        }
    }

    private final InstrumentSpec instrument;
    private final SplittableRandom random;
    private final TreeMap<Long, LinkedHashSet<Resting>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, LinkedHashSet<Resting>> asks = new TreeMap<>();
    private final List<Resting> all = new ArrayList<>();
    private final List<MarketEvent> out = new ArrayList<>();
    private final int[] count = new int[2];
    private long ts, nextId = 1;
    private double mood; // -1 selling, +1 buying

    private SyntheticMarket(InstrumentSpec instrument, long seed) {
        this.instrument = instrument;
        this.random = new SplittableRandom(seed);
    }

    /** Events in time order. Everything at {@code startNanos} is the opening book. */
    static List<MarketEvent> generate(InstrumentSpec instrument, long startNanos, int seconds, int eventsPerSecond,
                                      long middleTicks, long seed) {
        SyntheticMarket m = new SyntheticMarket(instrument, seed);
        m.ts = startNanos;
        for (int i = 0; i < ORDERS_A_SIDE; i++) {
            m.add(Side.BUY, middleTicks - 1 - i % DEPTH, m.size());
            m.add(Side.SELL, middleTicks + i % DEPTH, m.size());
        }
        long end = startNanos + seconds * 1_000_000_000L;
        while (true) {
            m.ts += 1 + (long) (-Math.log(1 - m.random.nextDouble()) / eventsPerSecond * 1e9);
            if (m.ts >= end) return m.out;
            m.next();
        }
    }

    private void next() {
        mood = 0.999 * mood + 0.045 * (random.nextDouble() * 2 - 1);
        long bid = bids.firstKey(), ask = asks.firstKey();
        if (ask - bid > 1 && random.nextDouble() < 0.5) { // someone steps into the gap
            Side side = random.nextDouble() < 0.5 + mood / 2 ? Side.BUY : Side.SELL;
            add(side, side == Side.BUY ? bid + 1 : ask - 1, size());
            return;
        }
        double what = random.nextDouble();
        if (what < 0.10) {
            trade(random.nextDouble() < 0.5 + mood / 2 ? Side.BUY : Side.SELL);
        } else if (what < 0.13) {
            shrink();
        } else {
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            double full = count[side.ordinal()] / (double) ORDERS_A_SIDE;
            if (random.nextDouble() < 1 - full / 2) {
                long away = Math.min(DEPTH - 1, (long) (-Math.log(1 - random.nextDouble()) * 3.5));
                add(side, side == Side.BUY ? bid - away : ask + away, size());
            } else {
                Resting r = all.get(random.nextInt(all.size()));
                if (book(r.side).size() > 3) remove(r);
            }
        }
    }

    private long size() {
        return random.nextInt(12) == 0 ? 10 + random.nextInt(25) : 1 + random.nextInt(6);
    }

    private void trade(Side buyerOrSeller) {
        TreeMap<Long, LinkedHashSet<Resting>> book = book(buyerOrSeller.opposite());
        if (book.size() <= 3) return;
        long price = book.firstKey();
        List<Resting> queue = List.copyOf(book.firstEntry().getValue());
        long there = queue.stream().mapToLong(r -> r.qty).sum();
        long left = Math.min(there, size() + (random.nextInt(8) == 0 ? 20 : 0));
        emit(new RealMarketEvent.Trade(ts, buyerOrSeller, price, left));
        for (Resting r : queue) {
            if (left == 0) break;
            long q = Math.min(left, r.qty);
            left -= q;
            if (q == r.qty) remove(r);
            else reduce(r, r.qty - q);
        }
    }

    private void shrink() {
        Resting r = all.get(random.nextInt(all.size()));
        if (r.qty > 1) reduce(r, 1 + random.nextLong(r.qty - 1));
    }

    private void add(Side side, long price, long qty) {
        Resting r = new Resting(nextId++, side, price, qty);
        r.slot = all.size();
        all.add(r);
        count[side.ordinal()]++;
        book(side).computeIfAbsent(price, p -> new LinkedHashSet<>()).add(r);
        emit(new RealMarketEvent.Add(ts, r.id, side, price, qty));
    }

    private void reduce(Resting r, long qty) {
        r.qty = qty;
        emit(new RealMarketEvent.Modify(ts, r.id, r.price, qty));
    }

    private void remove(Resting r) {
        LinkedHashSet<Resting> level = book(r.side).get(r.price);
        level.remove(r);
        if (level.isEmpty()) book(r.side).remove(r.price);
        Resting last = all.remove(all.size() - 1);
        if (last != r) {
            all.set(r.slot, last);
            last.slot = r.slot;
        }
        count[r.side.ordinal()]--;
        emit(new RealMarketEvent.Delete(ts, r.id));
    }

    private TreeMap<Long, LinkedHashSet<Resting>> book(Side side) { return side == Side.BUY ? bids : asks; }

    private void emit(RealMarketEvent e) { out.add(new MarketEvent(instrument, e)); }
}

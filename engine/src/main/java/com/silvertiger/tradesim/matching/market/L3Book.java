package com.silvertiger.tradesim.matching.market;

import com.silvertiger.tradesim.matching.Side;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/** Minimal order-level book with price-time priority. Not thread-safe (one per session thread). */
public final class L3Book implements ReplayBook {

    private static final class RealOrder {
        final long id;
        final Side side;
        long price;
        long qty;

        RealOrder(long id, Side side, long price, long qty) {
            this.id = id; this.side = side; this.price = price; this.qty = qty;
        }
    }

    private final Map<Long, RealOrder> byId = new HashMap<>();
    private final NavigableMap<Long, LinkedHashMap<Long, RealOrder>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<Long, LinkedHashMap<Long, RealOrder>> asks = new TreeMap<>();

    @Override
    public void apply(RealMarketEvent event) {
        switch (event) {
            case RealMarketEvent.Add a -> insert(new RealOrder(a.orderId(), a.side(), a.priceTicks(), a.qty()));
            case RealMarketEvent.Modify m -> modify(m);
            case RealMarketEvent.Delete d -> remove(d.orderId());
            case RealMarketEvent.Trade t -> { /* trade prints don't mutate the book; deltas follow */ }
            case RealMarketEvent.Clear c -> { byId.clear(); bids.clear(); asks.clear(); }
        }
    }

    private void insert(RealOrder o) {
        if (o.qty <= 0) return;
        byId.put(o.id, o);
        sideMap(o.side).computeIfAbsent(o.price, p -> new LinkedHashMap<>()).put(o.id, o);
    }

    private void modify(RealMarketEvent.Modify m) {
        RealOrder o = byId.get(m.orderId());
        if (o == null) return;
        if (m.qty() <= 0) { remove(o.id); return; }
        boolean losesPriority = m.priceTicks() != o.price || m.qty() > o.qty;
        if (losesPriority) {
            remove(o.id);
            insert(new RealOrder(o.id, o.side, m.priceTicks(), m.qty()));
        } else {
            o.qty = m.qty();
        }
    }

    private void remove(long orderId) {
        RealOrder o = byId.remove(orderId);
        if (o == null) return;
        NavigableMap<Long, LinkedHashMap<Long, RealOrder>> map = sideMap(o.side);
        LinkedHashMap<Long, RealOrder> level = map.get(o.price);
        if (level != null) {
            level.remove(orderId);
            if (level.isEmpty()) map.remove(o.price);
        }
    }

    private NavigableMap<Long, LinkedHashMap<Long, RealOrder>> sideMap(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    @Override
    public Iterator<PriceLevel> levelsFromBest(Side side) {
        return sideMap(side).entrySet().stream()
                .map(e -> new PriceLevel(e.getKey(), total(e.getValue())))
                .iterator();
    }

    @Override
    public Long bestPrice(Side side) {
        NavigableMap<Long, LinkedHashMap<Long, RealOrder>> map = sideMap(side);
        return map.isEmpty() ? null : map.firstKey();
    }

    @Override
    public long sizeAt(Side side, long priceTicks) {
        LinkedHashMap<Long, RealOrder> level = sideMap(side).get(priceTicks);
        return level == null ? 0 : total(level);
    }

    @Override
    public LinkedHashMap<Long, Long> queueAt(Side side, long priceTicks) {
        LinkedHashMap<Long, Long> out = new LinkedHashMap<>();
        LinkedHashMap<Long, RealOrder> level = sideMap(side).get(priceTicks);
        if (level != null) level.values().forEach(o -> out.put(o.id, o.qty));
        return out;
    }

    @Override
    public Optional<RealOrderView> order(long orderId) {
        RealOrder o = byId.get(orderId);
        return o == null ? Optional.empty() : Optional.of(new RealOrderView(o.id, o.side, o.price, o.qty));
    }

    private static long total(LinkedHashMap<Long, RealOrder> level) {
        long sum = 0;
        for (RealOrder o : level.values()) sum += o.qty;
        return sum;
    }
}

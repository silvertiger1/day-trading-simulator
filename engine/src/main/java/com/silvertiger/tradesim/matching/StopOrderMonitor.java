package com.silvertiger.tradesim.matching;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Holds dormant STOP / STOP_LIMIT / TRAILING_STOP orders and evaluates them on each replayed trade
 * print. Buy stops trigger on a print at or above the trigger, sell stops at or below. Trailing stops
 * ratchet their trigger only in the protective direction.
 */
final class StopOrderMonitor {

    private final Map<Long, SimOrder> dormant = new LinkedHashMap<>();
    /** Trailing stops: running high (sell) or running low (buy) since submission. */
    private final Map<Long, Long> extreme = new HashMap<>();

    void add(SimOrder order, Long lastTradePrice) {
        dormant.put(order.id(), order);
        if (order.type() == OrderType.TRAILING_STOP && lastTradePrice != null) {
            extreme.put(order.id(), lastTradePrice);
            order.setTriggerPrice(trailTrigger(order, lastTradePrice));
        }
    }

    boolean remove(long orderId) {
        extreme.remove(orderId);
        return dormant.remove(orderId) != null;
    }

    /** Returns orders triggered by this print (removed from the monitor), plus any whose trigger ratcheted. */
    Result onTrade(long price) {
        List<SimOrder> triggered = new ArrayList<>();
        List<SimOrder> ratcheted = new ArrayList<>();
        for (SimOrder o : dormant.values()) {
            if (o.type() == OrderType.TRAILING_STOP) {
                Long prev = extreme.get(o.id());
                long ext = prev == null ? price
                        : (o.side() == Side.SELL ? Math.max(prev, price) : Math.min(prev, price));
                extreme.put(o.id(), ext);
                long newTrigger = trailTrigger(o, ext);
                if (o.triggerPrice() == null || newTrigger != o.triggerPrice()) {
                    o.setTriggerPrice(newTrigger);
                    ratcheted.add(o);
                }
            }
            long trigger = o.triggerPrice();
            boolean fire = o.side() == Side.BUY ? price >= trigger : price <= trigger;
            if (fire) triggered.add(o);
        }
        for (SimOrder o : triggered) {
            remove(o.id());
            ratcheted.remove(o);
        }
        return new Result(triggered, ratcheted);
    }

    record Result(List<SimOrder> triggered, List<SimOrder> ratcheted) {}

    private static long trailTrigger(SimOrder o, long ext) {
        return o.side() == Side.SELL ? ext - o.trailAmount() : ext + o.trailAmount();
    }
}

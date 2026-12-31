package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.matching.OrderType;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;

/**
 * An order as the trader asked for it. Prices are whole ticks. {@code trigger} is for stops, {@code trail} for trailing
 * stops; leave out whatever the type doesn't use.
 */
public record OrderRequest(String symbol, Side side, OrderType type, long qty, Long limit, Long trigger, Long trail) {

    SimOrder toOrder(long id, long accountId) {
        if (side == null) throw new Refused("Choose buy or sell");
        if (type == null) throw new Refused("Choose an order type");
        if (qty <= 0) throw new Refused("Quantity must be at least 1");
        return switch (type) {
            case MARKET -> SimOrder.market(id, accountId, side, qty);
            case LIMIT -> SimOrder.limit(id, accountId, side, qty, need(limit, "a limit price"));
            case IOC -> SimOrder.ioc(id, accountId, side, qty, need(limit, "a limit price"));
            case FOK -> SimOrder.fok(id, accountId, side, qty, need(limit, "a limit price"));
            case STOP -> SimOrder.stop(id, accountId, side, qty, need(trigger, "a stop price"));
            case STOP_LIMIT -> SimOrder.stopLimit(id, accountId, side, qty, need(trigger, "a stop price"), need(limit, "a limit price"));
            case TRAILING_STOP -> {
                if (need(trail, "a trailing distance") <= 0) throw new Refused("The trailing distance must be at least one tick");
                yield SimOrder.trailingStop(id, accountId, side, qty, trail);
            }
        };
    }

    private static final long FURTHEST = 1_000_000_000; // keeps every price sum far from overflow

    private static long need(Long price, String what) {
        if (price == null) throw new Refused("This order type needs " + what);
        if (Math.abs(price) > FURTHEST) throw new Refused("That price is out of range");
        return price;
    }
}

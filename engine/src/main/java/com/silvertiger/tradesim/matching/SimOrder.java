package com.silvertiger.tradesim.matching;

import java.util.Objects;

/**
 * A user's simulated order. Prices are integer ticks and quantities are contracts/units,
 * so no floating point ever touches matching. Nullable price fields mirror the nullable
 * columns on {@code simulated_order}.
 */
public final class SimOrder {
    private final long id;
    private final long accountId;
    private final Side side;
    private final OrderType type;
    private final long qty;
    private final Long limitPrice;
    private final Long trailAmount;

    private Long triggerPrice;   // mutable: trailing stops ratchet it
    private long submittedTs;
    private Long arrivedTs;          // null while in flight
    private boolean cancelPending;   // cancel sent, not yet at the exchange
    private long filledQty;
    private int fillSeq;
    private OrderStatus status = OrderStatus.PENDING;
    private String statusReason;

    private SimOrder(long id, long accountId, Side side, OrderType type, long qty,
                     Long limitPrice, Long triggerPrice, Long trailAmount) {
        if (qty <= 0) throw new IllegalArgumentException("qty must be positive");
        this.id = id;
        this.accountId = accountId;
        this.side = Objects.requireNonNull(side);
        this.type = Objects.requireNonNull(type);
        this.qty = qty;
        this.limitPrice = limitPrice;
        this.triggerPrice = triggerPrice;
        this.trailAmount = trailAmount;
        validate();
    }

    public static SimOrder market(long id, long acct, Side side, long qty) {
        return new SimOrder(id, acct, side, OrderType.MARKET, qty, null, null, null);
    }

    public static SimOrder limit(long id, long acct, Side side, long qty, long limitPrice) {
        return new SimOrder(id, acct, side, OrderType.LIMIT, qty, limitPrice, null, null);
    }

    public static SimOrder ioc(long id, long acct, Side side, long qty, long limitPrice) {
        return new SimOrder(id, acct, side, OrderType.IOC, qty, limitPrice, null, null);
    }

    public static SimOrder fok(long id, long acct, Side side, long qty, long limitPrice) {
        return new SimOrder(id, acct, side, OrderType.FOK, qty, limitPrice, null, null);
    }

    public static SimOrder stop(long id, long acct, Side side, long qty, long triggerPrice) {
        return new SimOrder(id, acct, side, OrderType.STOP, qty, null, triggerPrice, null);
    }

    public static SimOrder stopLimit(long id, long acct, Side side, long qty, long triggerPrice, long limitPrice) {
        return new SimOrder(id, acct, side, OrderType.STOP_LIMIT, qty, limitPrice, triggerPrice, null);
    }

    public static SimOrder trailingStop(long id, long acct, Side side, long qty, long trailAmount) {
        return new SimOrder(id, acct, side, OrderType.TRAILING_STOP, qty, null, null, trailAmount);
    }

    private void validate() {
        switch (type) {
            case MARKET -> require(limitPrice == null && triggerPrice == null && trailAmount == null, "MARKET takes no prices");
            case LIMIT, IOC, FOK -> require(limitPrice != null, type + " requires limitPrice");
            case STOP -> require(triggerPrice != null, "STOP requires triggerPrice");
            case STOP_LIMIT -> require(triggerPrice != null && limitPrice != null, "STOP_LIMIT requires triggerPrice and limitPrice");
            case TRAILING_STOP -> require(trailAmount != null && trailAmount > 0, "TRAILING_STOP requires positive trailAmount");
        }
    }

    private static void require(boolean ok, String msg) {
        if (!ok) throw new IllegalArgumentException(msg);
    }

    // --- engine-internal mutators -------------------------------------------------------

    void markSubmitted(long ts) { this.submittedTs = ts; }

    void markArrived(long ts) { this.arrivedTs = ts; }

    void setCancelPending(boolean pending) { this.cancelPending = pending; }

    void setTriggerPrice(long trigger) { this.triggerPrice = trigger; }

    int applyFill(long q) {
        if (q <= 0 || q > remaining()) throw new IllegalStateException("bad fill qty " + q + " for order " + id);
        filledQty += q;
        status = remaining() == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
        return ++fillSeq;
    }

    void setStatus(OrderStatus status, String reason) {
        this.status = status;
        this.statusReason = reason;
    }

    // --- accessors ----------------------------------------------------------------------

    public long id() { return id; }
    public long accountId() { return accountId; }
    public Side side() { return side; }
    public OrderType type() { return type; }
    public long qty() { return qty; }
    public Long limitPrice() { return limitPrice; }
    public Long triggerPrice() { return triggerPrice; }
    public Long trailAmount() { return trailAmount; }
    public long submittedTs() { return submittedTs; }
    /** When the order reached the exchange; null while still in flight. */
    public Long arrivedTs() { return arrivedTs; }
    public boolean cancelPending() { return cancelPending; }
    public long filledQty() { return filledQty; }
    public long remaining() { return qty - filledQty; }
    public OrderStatus status() { return status; }
    public String statusReason() { return statusReason; }

    @Override
    public String toString() {
        return "SimOrder{id=" + id + ", acct=" + accountId + ", " + side + " " + type + " " + qty
                + ", limit=" + limitPrice + ", trigger=" + triggerPrice + ", filled=" + filledQty
                + ", status=" + status + (statusReason != null ? " (" + statusReason + ")" : "") + "}";
    }
}

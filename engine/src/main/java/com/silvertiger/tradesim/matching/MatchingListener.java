package com.silvertiger.tradesim.matching;

/**
 * Output port of the matching engine. The FillEngine (FIFO lots, P&L, margin) and the
 * persistence/STOMP layers hang off this; the engine itself knows nothing about them.
 */
public interface MatchingListener {
    void onFill(SimFill fill);

    void onOrderUpdated(SimOrder order);

    /** A cancel reached the exchange after the order had already reached a terminal state. */
    default void onCancelRejected(SimOrder order, String reason) { }
}

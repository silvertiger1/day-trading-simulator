package com.silvertiger.tradesim.matching;

public enum OrderStatus {
    /** Sent, still in flight to the exchange (latency model). */
    PENDING_NEW,
    /** Live at the exchange but dormant (stop / stop-limit / trailing stop awaiting trigger). */
    PENDING,
    WORKING, PARTIALLY_FILLED, FILLED, CANCELED, TRIGGERED, EXPIRED, REJECTED;

    public boolean isTerminal() {
        return this == FILLED || this == CANCELED || this == EXPIRED || this == REJECTED;
    }
}

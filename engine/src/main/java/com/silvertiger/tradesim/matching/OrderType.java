package com.silvertiger.tradesim.matching;

public enum OrderType {
    MARKET, LIMIT, STOP, STOP_LIMIT, IOC, FOK, TRAILING_STOP;

    boolean isDormantUntilTriggered() {
        return this == STOP || this == STOP_LIMIT || this == TRAILING_STOP;
    }

    /** Whether any unfilled remainder rests in the book after the marketable portion executes. */
    boolean restsRemainder() {
        return this == LIMIT || this == STOP_LIMIT;
    }
}

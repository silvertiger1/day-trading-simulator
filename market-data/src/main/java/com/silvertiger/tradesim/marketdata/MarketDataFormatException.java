package com.silvertiger.tradesim.marketdata;

/** The file isn't usable market-by-order data. The message says which line and what to do. */
public class MarketDataFormatException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public MarketDataFormatException(String message) { super(message); }
}

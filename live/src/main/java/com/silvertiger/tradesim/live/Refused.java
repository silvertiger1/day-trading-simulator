package com.silvertiger.tradesim.live;

/** A request that can't be carried out as asked. Nothing changed, and the message is fit to show the trader. */
public final class Refused extends RuntimeException {
    public Refused(String message) { super(message, null, false, false); }
}

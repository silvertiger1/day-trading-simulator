package com.silvertiger.tradesim.matching;

/** Thrown when an input arrives with a timestamp earlier than one already processed. */
public class CausalityViolationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public CausalityViolationException(long attemptedTs, long currentTs) {
        super("Event at ts=" + attemptedTs + " arrived after engine clock reached ts=" + currentTs
                + " (inputs must be merged in non-decreasing timestamp order)");
    }
}

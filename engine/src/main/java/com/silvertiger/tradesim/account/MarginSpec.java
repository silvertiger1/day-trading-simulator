package com.silvertiger.tradesim.account;

/**
 * Margin per contract, in cents. Exchanges and brokers change these often, so they are always supplied by the
 * caller and never built in.
 *
 * @param initialCents           needed to open a contract
 * @param maintenanceCents       needed to keep it open; falling below triggers a margin call
 * @param liquidationBufferCents how far above maintenance a margin call brings the account, so that the next small move
 *                               doesn't cause another
 */
public record MarginSpec(long initialCents, long maintenanceCents, long liquidationBufferCents) {
    public MarginSpec {
        if (maintenanceCents <= 0) throw new IllegalArgumentException("maintenance margin must be positive");
        if (initialCents < maintenanceCents) throw new IllegalArgumentException("initial margin must be at least maintenance margin");
        if (liquidationBufferCents < 0) throw new IllegalArgumentException("liquidation buffer must be >= 0");
    }

    /** With a buffer of a tenth of maintenance margin. */
    public MarginSpec(long initialCents, long maintenanceCents) {
        this(initialCents, maintenanceCents, maintenanceCents / 10);
    }

    /** Equity per contract that a margin call aims for. */
    long safeCents() { return Math.addExact(maintenanceCents, liquidationBufferCents); }
}

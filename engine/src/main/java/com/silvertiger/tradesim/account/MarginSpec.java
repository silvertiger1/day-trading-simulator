package com.silvertiger.tradesim.account;

/**
 * Margin per contract, in cents. Exchanges and brokers change these often, so they are always supplied by the
 * caller and never built in.
 *
 * @param initialCents     needed to open a contract
 * @param maintenanceCents needed to keep it open; falling below triggers a margin call
 */
public record MarginSpec(long initialCents, long maintenanceCents) {
    public MarginSpec {
        if (maintenanceCents <= 0) throw new IllegalArgumentException("maintenance margin must be positive");
        if (initialCents < maintenanceCents) throw new IllegalArgumentException("initial margin must be at least maintenance margin");
    }
}

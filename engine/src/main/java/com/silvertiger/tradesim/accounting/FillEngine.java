package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.MatchingListener;
import com.silvertiger.tradesim.matching.SimFill;
import com.silvertiger.tradesim.matching.SimOrder;

import java.util.Objects;

/**
 * Turns one matching engine's executions into booked lots and P&L. One per session, because a session trades one
 * instrument; every session of an account shares the same {@link PositionLedger}.
 *
 * <p>A fill is booked before anyone downstream hears about it, so a listener that reads the ledger while handling
 * an event always sees a position that already includes that fill.
 */
public final class FillEngine implements MatchingListener {

    private static final MatchingListener IGNORE = new MatchingListener() {
        @Override public void onFill(SimFill fill) { }
        @Override public void onOrderUpdated(SimOrder order) { }
    };

    private final InstrumentSpec instrument;
    private final PositionLedger ledger;
    private final AccountingListener accounting;
    private final MatchingListener next;

    public FillEngine(InstrumentSpec instrument, PositionLedger ledger, AccountingListener accounting) {
        this(instrument, ledger, accounting, IGNORE);
    }

    /** @param next receives every matching event unchanged, after booking (e.g. the STOMP layer in slice 6) */
    public FillEngine(InstrumentSpec instrument, PositionLedger ledger, AccountingListener accounting, MatchingListener next) {
        this.instrument = Objects.requireNonNull(instrument);
        this.ledger = Objects.requireNonNull(ledger);
        this.accounting = Objects.requireNonNull(accounting);
        this.next = Objects.requireNonNull(next);
    }

    @Override
    public void onFill(SimFill fill) {
        BookedFill booked = ledger.book(instrument, fill);
        accounting.onFillBooked(booked);
        next.onFill(fill);
    }

    @Override
    public void onOrderUpdated(SimOrder order) {
        next.onOrderUpdated(order);
    }

    @Override
    public void onCancelRejected(SimOrder order, String reason) {
        next.onCancelRejected(order, reason);
    }
}

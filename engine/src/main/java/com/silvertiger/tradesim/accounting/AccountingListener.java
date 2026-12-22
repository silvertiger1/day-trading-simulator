package com.silvertiger.tradesim.accounting;

/** Output port of the {@link FillEngine}. AccountService (slice 3) and persistence (slice 4) hang off this. */
@FunctionalInterface
public interface AccountingListener {
    void onFillBooked(BookedFill booked);
}

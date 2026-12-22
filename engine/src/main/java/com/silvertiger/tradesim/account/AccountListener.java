package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.matching.SimOrder;

/**
 * Output port of {@link AccountService}, for persistence (slice 4) and live updates (slice 6). Listeners may read
 * the account but must not send orders from inside a callback.
 */
public interface AccountListener {
    AccountListener NONE = new AccountListener() { };

    default void onFill(BookedFill fill, long feeCents) { }

    default void onOrderUpdated(SimOrder order) { }

    default void onCancelRejected(SimOrder order, String reason) { }

    /** Called just before the liquidation order is sent. */
    default void onMarginCall(MarginCall call) { }
}

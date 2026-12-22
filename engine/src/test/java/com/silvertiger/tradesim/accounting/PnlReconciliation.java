package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.Side;

import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks booked fills against two calculations that share no logic with {@link PositionLedger}:
 * <ol>
 *   <li><b>Cash flow.</b> Money in minus money out, plus the open position at the mark, must equal realised plus
 *       unrealised P&L. True under any lot-matching rule, so it catches lost or invented money.</li>
 *   <li><b>One contract at a time.</b> A queue holding every contract individually, matched first in, first out.
 *       Slow and obvious; catches closing the wrong lot.</li>
 * </ol>
 */
final class PnlReconciliation {
    private final PositionLedger ledger;
    private final InstrumentSpec instrument;
    private final long accountId;

    private long cashCents, signedQty, unitRealizedCents, consumptionTotalCents;
    private final Deque<Long> unitEntries = new ArrayDeque<>(); // one entry price per open contract
    long fills, closes, reversals;

    PnlReconciliation(PositionLedger ledger, InstrumentSpec instrument, long accountId) {
        this.ledger = ledger;
        this.instrument = instrument;
        this.accountId = accountId;
    }

    void check(BookedFill b, long markTicks) {
        long price = b.fill().priceTicks(), tick = instrument.tickValueCents();
        int dir = b.fill().side() == Side.BUY ? 1 : -1;
        for (long i = 0; i < b.fill().qty(); i++) {
            if (signedQty * dir < 0) unitRealizedCents += -dir * (price - unitEntries.removeFirst()) * tick;
            else unitEntries.addLast(price);
            signedQty += dir;
            cashCents -= dir * price * tick;
        }
        consumptionTotalCents += b.realizedPnlCents();
        fills++;
        if (!b.consumptions().isEmpty()) closes++;
        if (b.isReversal()) reversals++;

        PortfolioPosition p = ledger.position(accountId, instrument);
        assertEquals(b.position(), p);
        assertEquals(signedQty, p.qty(), "position");
        assertEquals(unitRealizedCents, p.realizedPnlCents(), "realised P&L vs contract-by-contract FIFO");
        assertEquals(consumptionTotalCents, p.realizedPnlCents(), "rollup vs audit trail");
        assertEquals(cashCents + signedQty * markTicks * tick,
                p.realizedPnlCents() + ledger.unrealizedPnlCents(accountId, instrument, markTicks), "cash flow");
        assertEquals(Math.abs(signedQty),
                ledger.openLots(accountId, instrument).stream().mapToLong(PositionLot::qtyRemaining).sum(), "open lots");
    }
}

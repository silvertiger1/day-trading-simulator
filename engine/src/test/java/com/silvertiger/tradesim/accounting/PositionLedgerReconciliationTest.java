package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.Liquidity;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import org.junit.jupiter.api.Test;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PositionLedgerReconciliationTest {

    /** 20,000 random fills on each of the five instruments, reconciled after every single one. */
    @Test
    void randomFillsReconcileAfterEveryFill() {
        PositionLedger ledger = new PositionLedger();
        SplittableRandom rng = new SplittableRandom(42);
        long order = 1;
        for (InstrumentSpec instrument : CmeInstruments.ALL) {
            PnlReconciliation check = new PnlReconciliation(ledger, instrument, 1);
            long price = 24_000;
            for (int i = 0; i < 20_000; i++) {
                price += rng.nextInt(-5, 6);
                // Lean against the position so it keeps crossing zero instead of drifting away.
                long pos = ledger.position(1, instrument).qty();
                boolean buy = rng.nextInt(100) < (pos > 0 ? 35 : 65);
                SimFill f = new SimFill(order++, 1, 1, buy ? Side.BUY : Side.SELL, price, 1 + rng.nextInt(10), i, Liquidity.TAKER);
                check.check(ledger.book(instrument, f), price + rng.nextInt(-20, 21));
            }
            assertTrue(check.reversals > 1_000 && check.closes > check.reversals, "stream must exercise closes and reversals");
        }
    }
}

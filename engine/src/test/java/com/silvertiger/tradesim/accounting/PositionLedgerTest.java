package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.Liquidity;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.matching.Side.BUY;
import static com.silvertiger.tradesim.matching.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PositionLedgerTest {

    static final long ACCT = 1;
    final PositionLedger ledger = new PositionLedger();
    long nextOrder = 1, ts = 1;

    /** A single-fill order. */
    BookedFill trade(Side side, long qty, long price) {
        return ledger.book(ES, new SimFill(nextOrder++, ACCT, 1, side, price, qty, ts++, Liquidity.TAKER));
    }

    static SimFill fill(long order, int seq, Side side, long price, long qty, long ts) {
        return new SimFill(order, ACCT, seq, side, price, qty, ts, Liquidity.MAKER);
    }

    @Test
    void openingFillCreatesALotAndRealisesNothing() {
        BookedFill b = trade(BUY, 3, 100);
        assertTrue(b.consumptions().isEmpty());
        assertEquals(0, b.realizedPnlCents());
        assertEquals(new PositionLot(1, ACCT, ES.id(), PositionSide.LONG, 3, 3, 100, 1, b.fillId()), b.openedLot());
        assertEquals(new PortfolioPosition(ACCT, ES.id(), 3, 0), b.position());
    }

    @Test
    void sameDirectionFillAddsASeparateLot() {
        trade(BUY, 1, 100);
        trade(BUY, 2, 110);
        assertEquals(List.of(100L, 110L), ledger.openLots(ACCT, ES).stream().map(PositionLot::entryPriceTicks).toList());
        assertEquals(3, ledger.position(ACCT, ES).qty());
    }

    /** The case that separates FIFO from average cost: averaging would realise half as much here. */
    @Test
    void closesTheOldestLotFirst() {
        trade(BUY, 1, 100);
        trade(BUY, 1, 110);
        BookedFill b = trade(SELL, 1, 120);
        assertEquals(20 * 1250, b.realizedPnlCents()); // average cost would say 15 ticks
        assertEquals(110, ledger.openLots(ACCT, ES).get(0).entryPriceTicks());
    }

    @Test
    void oneFillSpanningLotsRecordsEachLotSeparately() {
        PositionLot first = trade(BUY, 2, 100).openedLot();
        PositionLot second = trade(BUY, 3, 108).openedLot();
        BookedFill b = trade(SELL, 4, 104);
        assertEquals(List.of(
                new LotConsumption(1, b.fillId(), first.id(), 2, 100, 104, 2 * 4 * 1250),
                new LotConsumption(2, b.fillId(), second.id(), 2, 108, 104, 2 * -4 * 1250)), b.consumptions());
        assertNull(b.openedLot());
        PositionLot left = ledger.openLots(ACCT, ES).get(0);
        assertEquals(3, left.qtyOpened());
        assertEquals(1, left.qtyRemaining());
    }

    @Test
    void shortsProfitWhenPriceFalls() {
        trade(SELL, 2, 100);
        assertEquals(-2, ledger.position(ACCT, ES).qty());
        assertEquals(2 * 10 * 1250, trade(BUY, 2, 90).realizedPnlCents());
        assertTrue(ledger.position(ACCT, ES).isFlat());
    }

    @Test
    void reversalClosesEverythingThenOpensTheRemainderTheOtherWay() {
        trade(BUY, 2, 100);
        BookedFill b = trade(SELL, 5, 97);
        assertTrue(b.isReversal());
        assertEquals(-3 * 2 * 1250, b.realizedPnlCents());
        assertEquals(PositionSide.SHORT, b.openedLot().side());
        assertEquals(3, b.openedLot().qtyOpened());
        assertEquals(97, b.openedLot().entryPriceTicks());
        assertEquals(-3, b.position().qty());
    }

    @Test
    void exactCloseGoesFlatAndTheNextFillStartsAfresh() {
        trade(BUY, 2, 100);
        BookedFill close = trade(SELL, 2, 101);
        assertFalse(close.isReversal());
        assertTrue(ledger.openLots(ACCT, ES).isEmpty());
        assertEquals(PositionSide.SHORT, trade(SELL, 1, 105).openedLot().side());
        assertEquals(2 * 1250, ledger.position(ACCT, ES).realizedPnlCents()); // running total survives going flat
    }

    @Test
    void unrealisedPnlAndAverageEntryComeFromTheOpenLots() {
        trade(BUY, 1, 24_000);
        trade(BUY, 3, 24_004);
        assertEquals((10 + 3 * 6) * 1250, ledger.unrealizedPnlCents(ACCT, ES, 24_010));
        assertEquals(0, new BigDecimal("6000.75").compareTo(ledger.averageEntryPrice(ACCT, ES).orElseThrow()));
        trade(SELL, 4, 24_010);
        assertEquals(0, ledger.unrealizedPnlCents(ACCT, ES, 99_999));
        assertEquals(Optional.empty(), ledger.averageEntryPrice(ACCT, ES));
    }

    @Test
    void accountsAndInstrumentsAreIndependent() {
        ledger.book(ES, new SimFill(1, 1, 1, BUY, 100, 1, 1, Liquidity.TAKER));
        ledger.book(CL, new SimFill(2, 1, 1, SELL, 7_000, 1, 1, Liquidity.TAKER));
        ledger.book(ES, new SimFill(3, 2, 1, SELL, 100, 1, 1, Liquidity.TAKER));
        assertEquals(1, ledger.position(1, ES).qty());
        assertEquals(-1, ledger.position(1, CL).qty());
        assertEquals(-1, ledger.position(2, ES).qty());
        assertEquals(0, ledger.position(2, CL).qty());
    }

    @Test
    void repeatedOrMissingFillIsRejected() {
        ledger.book(ES, fill(7, 1, BUY, 100, 1, 1));
        assertThrows(IllegalStateException.class, () -> ledger.book(ES, fill(7, 1, BUY, 100, 1, 1)));
        assertThrows(IllegalStateException.class, () -> ledger.book(ES, fill(7, 3, BUY, 100, 1, 2)));
        ledger.book(ES, fill(7, 2, BUY, 100, 1, 2));
        assertEquals(2, ledger.position(ACCT, ES).qty());
    }

    @Test
    void fillEarlierThanTheLastOneIsRejected() {
        ledger.book(ES, fill(1, 1, BUY, 100, 1, 50));
        assertThrows(IllegalStateException.class, () -> ledger.book(ES, fill(2, 1, SELL, 100, 1, 49)));
        ledger.book(ES, fill(2, 1, SELL, 100, 1, 50)); // the same instant is fine
    }

    @Test
    void changingAnInstrumentsTermsMidPositionIsRejected() {
        ledger.book(ES, fill(1, 1, BUY, 100, 1, 1));
        InstrumentSpec sameIdOtherTerms = InstrumentSpec.of(ES.id(), "ES", "0.25", "5");
        assertThrows(IllegalArgumentException.class, () -> ledger.book(sameIdOtherTerms, fill(2, 1, SELL, 100, 1, 2)));
    }

    /** Overflow on the second lot must not leave the first one closed. */
    @Test
    void rejectedFillLeavesTheLedgerUntouched() {
        trade(BUY, 1, 0);
        trade(BUY, 4, -Long.MAX_VALUE / 2);
        List<PositionLot> lots = ledger.openLots(ACCT, ES);
        PortfolioPosition before = ledger.position(ACCT, ES);
        SimFill tooBig = fill(99, 1, SELL, 10, 5, 100);

        assertThrows(ArithmeticException.class, () -> ledger.book(ES, tooBig));

        assertEquals(lots, ledger.openLots(ACCT, ES));
        assertEquals(before, ledger.position(ACCT, ES));
        BookedFill next = ledger.book(ES, fill(99, 1, SELL, 10, 1, 100)); // same fillSeq still available
        assertEquals(3, next.fillId());
        assertEquals(1, next.consumptions().get(0).id());
    }
}

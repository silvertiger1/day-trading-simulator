package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.FixedLatency;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.MatchingListener;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Modify;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FillEngine driven by the real MatchingEngine, not by hand-made fills. */
class FillEngineTest {

    static final long ACCT = 1;
    final PositionLedger ledger = new PositionLedger();
    final List<BookedFill> booked = new ArrayList<>();

    @Test
    void marketOrderWalkingTwoLevelsOpensOneLotPerFill() {
        MatchingEngine engine = new MatchingEngine(new L3Book(), new FillEngine(ES, ledger, booked::add));
        engine.onMarketEvent(new Add(1, 1, Side.SELL, 100, 2));
        engine.onMarketEvent(new Add(2, 2, Side.SELL, 101, 5));
        engine.submit(SimOrder.market(10, ACCT, Side.BUY, 4), 3);
        assertEquals(List.of(100L, 101L), ledger.openLots(ACCT, ES).stream().map(PositionLot::entryPriceTicks).toList());
        assertEquals(4, ledger.position(ACCT, ES).qty());
    }

    @Test
    void restingOrderFilledInPiecesClosesAcrossItsPartialFills() {
        MatchingEngine engine = new MatchingEngine(new L3Book(), new FillEngine(ES, ledger, booked::add));
        engine.onMarketEvent(new Add(1, 1, Side.SELL, 100, 3));
        engine.submit(SimOrder.market(10, ACCT, Side.BUY, 3), 2);
        engine.submit(SimOrder.limit(11, ACCT, Side.SELL, 3, 104), 3);
        engine.onMarketEvent(new Trade(4, Side.BUY, 104, 1));
        engine.onMarketEvent(new Trade(5, Side.BUY, 104, 2));
        assertEquals(List.of(0L, 4 * 1250L, 2 * 4 * 1250L), booked.stream().map(BookedFill::realizedPnlCents).toList());
        assertTrue(ledger.position(ACCT, ES).isFlat());
    }

    @Test
    void twoSessionsOfOneAccountShareTheLedgerButNotPositions() {
        MatchingEngine es = new MatchingEngine(new L3Book(), new FillEngine(ES, ledger, booked::add));
        MatchingEngine cl = new MatchingEngine(new L3Book(), new FillEngine(CL, ledger, booked::add));
        es.onMarketEvent(new Add(1, 1, Side.SELL, 24_000, 1));
        cl.onMarketEvent(new Add(1, 1, Side.BUY, 7_000, 1));
        es.submit(SimOrder.market(10, ACCT, Side.BUY, 1), 2);
        cl.submit(SimOrder.market(11, ACCT, Side.SELL, 1), 2);
        assertEquals(1, ledger.position(ACCT, ES).qty());
        assertEquals(-1, ledger.position(ACCT, CL).qty());
        assertEquals(List.of(1L, 2L), booked.stream().map(BookedFill::fillId).toList());
    }

    @Test
    void downstreamSeesEveryEventAndAnAlreadyUpdatedLedger() {
        List<String> seen = new ArrayList<>();
        MatchingListener next = new MatchingListener() {
            @Override public void onFill(SimFill f) { seen.add("fill, position " + ledger.position(ACCT, ES).qty()); }
            @Override public void onOrderUpdated(SimOrder o) { seen.add(o.status().toString()); }
            @Override public void onCancelRejected(SimOrder o, String reason) { seen.add("cancel rejected"); }
        };
        MatchingEngine engine = new MatchingEngine(new L3Book(),
                new FillEngine(ES, ledger, b -> seen.add("booked"), next), new FixedLatency(0, 10));
        engine.onMarketEvent(new Add(1, 1, Side.BUY, 99, 1));
        engine.submit(SimOrder.limit(10, ACCT, Side.BUY, 1, 99), 2);
        engine.onMarketEvent(new Modify(3, 1, 99, 1));
        engine.cancel(10, 4);                                   // sent, lands at ts=14
        engine.onMarketEvent(new Trade(5, Side.SELL, 99, 2));   // fills first
        engine.drainScheduled();
        assertEquals(List.of("WORKING", "WORKING", "booked", "fill, position 1", "FILLED", "cancel rejected"), seen);
    }
}

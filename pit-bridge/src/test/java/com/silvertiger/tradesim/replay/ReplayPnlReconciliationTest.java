package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.DataGenerator;
import com.quantrse.orderbook.Message;
import com.quantrse.orderbook.SequenceGapHandler;
import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.FillEngine;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.accounting.PositionLedger;
import com.silvertiger.tradesim.matching.JitteredLatency;
import com.silvertiger.tradesim.matching.Liquidity;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.L3Book;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole pipeline: 200,000 generated L3 messages through the matching engine, with a random trader sending all
 * seven order types under jittered latency, and P&L reconciled against its cash flows after every fill.
 */
class ReplayPnlReconciliationTest {

    /** pit-order-book's synthetic stock: one-cent ticks, one share. */
    static final InstrumentSpec SIM1 = InstrumentSpec.of(100, "SIM1", "0.01", "1");
    static final long ACCT = 1;

    private record Run(List<BookedFill> fills, long realized, long qty) {}

    @Test
    void pnlReconcilesOverAFullReplayAndTheReplayIsDeterministic() {
        Run first = replay();
        long maker = first.fills().stream().filter(b -> b.fill().liquidity() == Liquidity.MAKER).count();
        assertTrue(first.fills().size() > 1_000, "too few fills to mean anything: " + first.fills().size());
        assertTrue(maker > 100 && maker < first.fills().size() - 100, "needs both maker and taker fills: " + maker);
        assertTrue(first.fills().stream().filter(BookedFill::isReversal).count() > 100, "needs reversals");
        assertEquals(first, replay(), "same seed must give identical fills, lots and P&L");
    }

    private static Run replay() {
        PositionLedger ledger = new PositionLedger();
        List<BookedFill> fills = new ArrayList<>();
        long[] cash = {0}, pos = {0};
        FillEngine accounting = new FillEngine(SIM1, ledger, b -> {
            fills.add(b);
            long signed = (b.fill().side() == Side.BUY ? 1 : -1) * b.fill().qty();
            cash[0] -= signed * b.fill().priceTicks();
            pos[0] += signed;
            long mark = b.fill().priceTicks();
            assertEquals(pos[0], b.position().qty());
            assertEquals(cash[0] + pos[0] * mark,
                    b.position().realizedPnlCents() + ledger.unrealizedPnlCents(ACCT, SIM1, mark));
        });
        L3Book book = new L3Book();
        MatchingEngine engine = new MatchingEngine(book, accounting, new JitteredLatency(2_000, 1_000, 3_000, 7));
        PitReplayDriver driver = new PitReplayDriver(new SequenceGapHandler(0, 1_000),
                new PitMessageAdapter(new PriceScale(0.01), PitMessageAdapter.SystemMessagePolicy.IGNORE), book, engine, null);

        SplittableRandom rng = new SplittableRandom(11);
        long nextId = 1;
        int i = 0;
        for (Message m : DataGenerator.generateMessages(200_000, 42L)) {
            driver.onRawMessage(m);
            if (++i % 40 != 0 || engine.lastTradePrice() == null) continue;
            engine.submit(randomOrder(nextId, rng, engine.lastTradePrice(), pos[0]), m.timestampNs());
            if (nextId > 20 && rng.nextInt(3) == 0) engine.cancel(nextId - rng.nextInt(20), m.timestampNs());
            nextId++;
        }
        driver.finish();
        return new Run(fills, ledger.position(ACCT, SIM1).realizedPnlCents(), pos[0]);
    }

    private static SimOrder randomOrder(long id, SplittableRandom rng, long last, long position) {
        Side side = rng.nextInt(100) < (position > 0 ? 30 : 70) ? Side.BUY : Side.SELL;
        int away = side == Side.BUY ? -1 : 1;
        long qty = 1 + rng.nextInt(200), off = rng.nextInt(4);
        return switch (rng.nextInt(7)) {
            case 0 -> SimOrder.market(id, ACCT, side, qty);
            case 1 -> SimOrder.limit(id, ACCT, side, qty, last + away * off);
            case 2 -> SimOrder.ioc(id, ACCT, side, qty, last - away * off);
            case 3 -> SimOrder.fok(id, ACCT, side, qty, last - away * off);
            case 4 -> SimOrder.stop(id, ACCT, side, qty, last - away * (1 + off));
            case 5 -> SimOrder.stopLimit(id, ACCT, side, qty, last - away * (1 + off), last - away * (2 + off));
            default -> SimOrder.trailingStop(id, ACCT, side, qty, 1 + off);
        };
    }
}

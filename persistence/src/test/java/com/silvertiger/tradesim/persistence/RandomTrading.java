package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static com.silvertiger.tradesim.accounting.CmeInstruments.CL;
import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.accounting.CmeInstruments.NQ;

/** A made-up three-instrument market, and a trader whose decisions depend only on the event number. */
final class RandomTrading {
    static final List<InstrumentSpec> INSTRUMENTS = List.of(ES, NQ, CL);

    private RandomTrading() { }

    static AccountSetup setup(String name) {
        List<AccountSetup.Session> sessions = new ArrayList<>();
        for (InstrumentSpec i : INSTRUMENTS) {
            sessions.add(new AccountSetup.Session(i, new MarginSpec(40_000, 38_000), new MarkRules(4, 30), 210, new LatencySettings(2, 1, 4, 99 + i.id())));
        }
        return new AccountSetup(name, 1_500_000, new RiskLimits(6, 12, 25, 1_200_000), sessions);
    }

    static List<MarketEvent> market(int rounds, long seed) {
        SplittableRandom rng = new SplittableRandom(seed);
        List<MarketEvent> out = new ArrayList<>();
        long[] price = {20_000, 20_000, 20_000};
        long id = 1, ts = 1;
        List<List<Long>> live = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (int r = 0; r < rounds; r++) {
            int k = rng.nextInt(3);
            InstrumentSpec i = INSTRUMENTS.get(k);
            ts += rng.nextInt(1, 5);
            if (r % 700 == 699) {
                out.add(new MarketEvent(i, new RealMarketEvent.Clear(ts)));
                live.get(k).clear();
            }
            while (live.get(k).size() > 8) out.add(new MarketEvent(i, new RealMarketEvent.Delete(ts, live.get(k).remove(0))));
            long p = price[k] += rng.nextInt(-6, 7);
            // Clear anything the new price would cross, so the book stays valid.
            for (long gone : live.get(k)) out.add(new MarketEvent(i, new RealMarketEvent.Delete(ts, gone)));
            live.get(k).clear();
            int weather = rng.nextInt(12), gap = weather == 0 ? 15 : 0; // now and then the spread blows out or the bids vanish
            for (int d = 1 + gap; d <= 3 + gap; d++) {
                if (weather != 1) {
                    out.add(new MarketEvent(i, new RealMarketEvent.Add(ts, id, Side.BUY, p - d, 5 + rng.nextInt(20))));
                    live.get(k).add(id++);
                }
                out.add(new MarketEvent(i, new RealMarketEvent.Add(ts, id, Side.SELL, p + d, 5 + rng.nextInt(20))));
                live.get(k).add(id++);
            }
            out.add(new MarketEvent(i, new RealMarketEvent.Modify(ts, id - 1, p + 3 + gap, 4)));
            Side aggressor = rng.nextInt(10) == 0 ? null : rng.nextBoolean() ? Side.BUY : Side.SELL;
            out.add(new MarketEvent(i, new RealMarketEvent.Trade(ts, aggressor, p + rng.nextInt(-2, 3), 1 + rng.nextInt(12))));
        }
        return out;
    }

    /** What the trader does after the event just applied. */
    static void act(SimulationRun run, MarketEvent e) {
        if (!(e.event() instanceof RealMarketEvent.Trade t)) return;
        SplittableRandom rng = new SplittableRandom(run.eventCursor() * 7_919);
        if (rng.nextInt(400) == 0) run.startNewDay();
        for (int n = rng.nextInt(3); n > 0; n--) run.submit(e.instrument(), order(run, rng, t.priceTicks()));
        if (rng.nextInt(4) == 0) run.cancel(run.nextOrderId() - rng.nextInt(1, 15));
    }

    private static SimOrder order(SimulationRun run, SplittableRandom rng, long p) {
        long id = run.nextOrderId(), acct = run.accountId(), qty = 1 + rng.nextInt(7);
        Side side = rng.nextBoolean() ? Side.BUY : Side.SELL;
        int away = side == Side.BUY ? -1 : 1;
        long off = rng.nextInt(1, 5);
        return switch (rng.nextInt(7)) {
            case 0 -> SimOrder.market(id, acct, side, qty);
            case 1 -> SimOrder.limit(id, acct, side, qty, p + away * off);
            case 2 -> SimOrder.ioc(id, acct, side, qty, p - away * off);
            case 3 -> SimOrder.fok(id, acct, side, qty, p - away * off);
            case 4 -> SimOrder.stop(id, acct, side, qty, p - away * off);
            case 5 -> SimOrder.stopLimit(id, acct, side, qty, p - away * off, p - away * (off + 1));
            default -> SimOrder.trailingStop(id, acct, side, qty, off);
        };
    }

    /** Trades until {@code untilEvent} events have been applied, or to the end of the data. Returns false at the end. */
    static boolean trade(SimulationRun run, long untilEvent) throws SQLException {
        while (run.eventCursor() < untilEvent) {
            MarketEvent e = run.step();
            if (e == null) return false;
            act(run, e);
        }
        return true;
    }
}

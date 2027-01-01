package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.AccountSnapshot;
import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.PositionLot;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Add;
import com.silvertiger.tradesim.matching.market.RealMarketEvent.Trade;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;

/**
 * Run it twice. The first run buys, joins a queue to sell, saves and exits. The second is a new program that picks up
 * the account, still in its place in the queue. Prices, margin and fees are invented.
 */
public final class SaveAndResumeDemo {

    private static final String NAME = "save-and-resume-demo-2";

    public static void main(String[] args) throws SQLException {
        DataSource db = Database.fromEnvironment();
        try {
            Database.migrate(db);
        } catch (SQLException e) {
            System.out.println("Can't use the database: " + e.getMessage());
            System.out.println("Is it running? Start it with: docker compose up -d --wait");
            System.exit(1);
        }
        SimulationStore store = new SimulationStore(db);
        OptionalLong saved = store.findAccount(NAME);
        SimulationRun run = saved.isPresent() ? store.resume(saved.getAsLong()) : store.open(setup(), marketData(store));

        if (run.isFinished()) {
            System.out.println("Already finished in an earlier run. What was saved:");
        } else if (saved.isEmpty()) {
            System.out.println("First run: opening a new account");
            run.stepInstant();
            run.submit(ES, SimOrder.market(1, run.accountId(), Side.BUY, 2));
            run.step();
            run.submit(ES, SimOrder.limit(2, run.accountId(), Side.SELL, 2, 24_008));
            run.step();
            run.save();
            show(run);
            System.out.println("Saved. Run this again to pick up where it left off.");
            return;
        } else {
            System.out.println("Second run: account found in the database and resumed");
            show(run);
            System.out.println("Replaying the rest of the market...");
            while (run.step() != null) { }
            run.finish();
            run.save();
        }
        show(run);
    }

    private static AccountSetup setup() {
        return new AccountSetup(NAME, 500_000, RiskLimits.NONE,
                List.of(new AccountSetup.Session(ES, new MarginSpec(100_000, 80_000), 225, LatencySettings.NONE)));
    }

    private static long marketData(SimulationStore store) throws SQLException {
        OptionalLong existing = store.findMarketData(NAME);
        if (existing.isPresent()) return existing.getAsLong();
        return store.importMarketData(NAME, List.of(
                new MarketEvent(ES, new Add(1, 3, Side.BUY, 23_999, 5)),    // 5999.75 bid
                new MarketEvent(ES, new Add(1, 1, Side.SELL, 24_000, 5)),   // 6000.00 offered
                new MarketEvent(ES, new Add(2, 2, Side.SELL, 24_008, 30)),  // 30 contracts already waiting at 6002.00
                new MarketEvent(ES, new Trade(3, Side.BUY, 24_008, 12)),    // 12 of them trade
                new MarketEvent(ES, new Trade(4, Side.BUY, 24_008, 10)),    // after the restart: 10 more
                new MarketEvent(ES, new Trade(5, Side.BUY, 24_008, 10)))); // the last 8, then our 2
    }

    private static void show(SimulationRun run) {
        AccountSnapshot a = run.snapshot();
        System.out.printf(Locale.ROOT, "  market events replayed %d   cash $%,.2f   fees $%.2f   realised P&L $%,.2f%n",
                run.eventCursor(), a.cashCents() / 100.0, a.feesCents() / 100.0, a.realizedPnlCents() / 100.0);
        for (PositionLot l : run.openLots(ES)) {
            System.out.printf("  holding %s %d ES from %s%n", l.side(), l.qtyRemaining(), ES.toPrice(l.entryPriceTicks()));
        }
        for (SimOrder o : run.session(ES).workingOrders()) {
            System.out.printf("  working %s %d ES at %s, %d contracts ahead in the queue%n", o.side(), o.remaining(),
                    ES.toPrice(o.limitPrice()), run.session(ES).queueAheadQty(o.id()).orElse(0L));
        }
        if (run.openLots(ES).isEmpty() && run.session(ES).workingOrders().isEmpty()) System.out.println("  flat, no working orders");
    }
}

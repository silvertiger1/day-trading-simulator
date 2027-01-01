package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.SplittableRandom;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SaveAndResumeTest {

    TestDatabase db;
    SimulationStore store;

    @BeforeEach void open() throws SQLException {
        db = new TestDatabase();
        store = new SimulationStore(db.dataSource);
    }

    @AfterEach void close() throws SQLException { db.close(); }

    /**
     * One account trades straight through. Another is saved at random moments, trades on past the save, is thrown away
     * as if the program had crashed, and is resumed. Both must leave exactly the same rows.
     */
    @Test
    void crashingAndResumingChangesNothing() throws SQLException {
        long data = store.importMarketData("market", RandomTrading.market(4_000, 5));

        SimulationRun straight = store.open(RandomTrading.setup("straight"), data);
        RandomTrading.trade(straight, Long.MAX_VALUE);
        straight.finish();
        straight.save();

        SplittableRandom rng = new SplittableRandom(1);
        SimulationRun run = store.open(RandomTrading.setup("crashing"), data);
        long id = run.accountId();
        int crashes = 0;
        boolean more = true;
        while (more) {
            more = RandomTrading.trade(run, run.eventCursor() + 1 + rng.nextInt(2_500));
            run.save();
            if (more) {
                RandomTrading.trade(run, run.eventCursor() + rng.nextInt(800)); // lost
                run = store.resume(id);
                crashes++;
            }
        }
        run.finish();
        run.save();

        List<String> expected = db.everythingSavedFor(straight.accountId());
        assertEquals(expected, db.everythingSavedFor(id));
        assertTrue(crashes >= 10, "crashes: " + crashes);
        long fills = db.count("SELECT count(*) FROM simulated_fill WHERE account_id = " + id);
        long calls = db.count("SELECT count(*) FROM margin_call WHERE account_id = " + id);
        long statuses = db.count("SELECT count(DISTINCT status) FROM simulated_order WHERE account_id = " + id);
        long types = db.count("SELECT count(DISTINCT order_type) FROM simulated_order WHERE account_id = " + id);
        System.out.printf("resume: %d crashes, %,d saved rows, %,d fills, %d margin calls%n", crashes, expected.size(), fills, calls);
        assertTrue(fills > 400 && calls > 0 && statuses >= 4 && types == 7, "must exercise the rules");
        assertTrue(store.resume(id).isFinished());
    }

    @Test
    void placeInTheQueueSurvivesARestart() throws SQLException {
        long data = store.importMarketData("queue", List.of(
                new MarketEvent(ES, new RealMarketEvent.Add(1, 1, Side.BUY, 100, 10)),
                new MarketEvent(ES, new RealMarketEvent.Add(3, 2, Side.BUY, 100, 50)),
                new MarketEvent(ES, new RealMarketEvent.Trade(4, Side.SELL, 100, 7)),
                new MarketEvent(ES, new RealMarketEvent.Trade(5, Side.SELL, 100, 4))));
        AccountSetup setup = new AccountSetup("queue", 10_000_000, RiskLimits.NONE,
                List.of(new AccountSetup.Session(ES, new MarginSpec(100, 80), 0, LatencySettings.NONE)));
        SimulationRun run = store.open(setup, data);
        run.step();
        run.submit(ES, SimOrder.limit(1, run.accountId(), Side.BUY, 1, 100)); // behind 10, ahead of the later 50
        run.save();                                                           // saved with 10 ahead
        run.step();
        run.step();
        run.save();                                                           // the queue has moved since
        assertEquals(3, db.count("SELECT queue_ahead_qty FROM simulated_order WHERE order_id = 1"));

        SimulationRun resumed = store.resume(run.accountId());
        assertEquals(3, resumed.session(ES).queueAheadQty(1).orElseThrow());
        resumed.step(); // 4 trade: 3 ahead of us, then us
        assertEquals(1, resumed.session(ES).positionQty());
    }

    @Test
    void savedResultsAddUpInTheDatabaseItself() throws SQLException {
        long id = tradedAccount();
        assertEquals(0, db.count("SELECT count(*) FROM position_lot l WHERE qty_remaining <> qty_opened - (SELECT"
                + " coalesce(sum(qty_consumed), 0) FROM fill_lot_consumption u WHERE u.account_id = l.account_id AND u.lot_id = l.lot_id)"));
        assertEquals(0, db.count("SELECT count(*) FROM simulated_order o WHERE filled_qty <> (SELECT coalesce(sum(qty), 0)"
                + " FROM simulated_fill f WHERE f.account_id = o.account_id AND f.order_id = o.order_id)"));
        assertEquals(0, db.count("SELECT count(*) FROM portfolio_position p WHERE qty <> (SELECT coalesce(sum(CASE side WHEN"
                + " 'BUY' THEN qty ELSE -qty END), 0) FROM simulated_fill f WHERE f.account_id = p.account_id AND f.instrument_id = p.instrument_id)"));
        assertEquals(0, db.count("SELECT realized_pnl_cents - (SELECT sum(realized_pnl_cents) FROM fill_lot_consumption)"
                + " FROM account WHERE id = " + id));
        assertEquals(0, db.count("SELECT fees_cents - (SELECT sum(fee_cents) FROM simulated_fill) FROM account WHERE id = " + id));
        assertEquals(0, db.count("SELECT count(*) FROM fill_lot_consumption u JOIN position_lot l USING (account_id, lot_id)"
                + " JOIN simulated_fill f USING (account_id, fill_id) JOIN instrument i ON i.id = l.instrument_id"
                + " WHERE u.realized_pnl_cents <> (f.price_ticks - l.entry_price_ticks) * u.qty_consumed"
                + " * CASE l.side WHEN 'LONG' THEN 1 ELSE -1 END * i.tick_size * i.contract_multiplier * 100"));
    }

    @Test
    void editedHistoryIsDetected() throws SQLException {
        long id = tradedAccount();
        String status = db.rows("SELECT status FROM simulated_order WHERE order_id = 2").get(0).replace("|", "");
        String[][] editsAndUndos = {
                {"UPDATE simulated_fill SET price_ticks = price_ticks + 1 WHERE fill_id = 3",
                        "UPDATE simulated_fill SET price_ticks = price_ticks - 1 WHERE fill_id = 3"},
                {"UPDATE simulated_order SET status = 'EXPIRED' WHERE order_id = 2",
                        "UPDATE simulated_order SET status = '" + status + "' WHERE order_id = 2"},
                {"UPDATE account SET cash_cents = cash_cents + 100, realized_pnl_cents = realized_pnl_cents + 100",
                        "UPDATE account SET cash_cents = cash_cents - 100, realized_pnl_cents = realized_pnl_cents - 100"},
                {"UPDATE account SET margin_used_cents = margin_used_cents + 1", "UPDATE account SET margin_used_cents = margin_used_cents - 1"},
                {"UPDATE account SET margin_reserved_cents = margin_reserved_cents + 1", "UPDATE account SET margin_reserved_cents = margin_reserved_cents - 1"},
                {"UPDATE session SET mark_hold_nanos = 1, mark_max_spread_ticks = 1", "UPDATE session SET mark_hold_nanos = 30, mark_max_spread_ticks = 4"},
                {"UPDATE position_lot SET qty_remaining = 1 WHERE lot_id = 1", "UPDATE position_lot SET qty_remaining = 0 WHERE lot_id = 1"},
                {"UPDATE market_data_event SET price_ticks = price_ticks - 40 WHERE kind = 'TRADE'",
                        "UPDATE market_data_event SET price_ticks = price_ticks + 40 WHERE kind = 'TRADE'"}};
        for (String[] e : editsAndUndos) {
            assertTrue(db.sql(e[0]) > 0);
            assertThrows(ResumeMismatchException.class, () -> store.resume(id), e[0]);
            db.sql(e[1]);
            store.resume(id); // and it is fine again once put back
        }
    }

    @Test
    void twoProgramsCannotBothSaveTheSameAccount() throws SQLException {
        long id = tradedAccount();
        SimulationRun a = store.resume(id), b = store.resume(id);
        a.step();
        a.save();
        b.step();
        assertThrows(IllegalStateException.class, b::save);
        assertEquals(a.eventCursor(), store.resume(id).eventCursor());
    }

    @Test
    void failedSaveChangesNothingAndCanBeRetried() throws SQLException {
        long id = tradedAccount();
        List<String> before = db.everythingSavedFor(id);
        SimulationRun run = store.resume(id);
        RandomTrading.trade(run, run.eventCursor() + 1_500);
        db.sql("ALTER TABLE fill_lot_consumption RENAME TO hidden");
        assertThrows(SQLException.class, run::save);
        db.sql("ALTER TABLE hidden RENAME TO fill_lot_consumption");
        assertEquals(before, db.everythingSavedFor(id));
        run.save();
        assertEquals(db.everythingSavedFor(id).size(), afterStraightRun(run.eventCursor()).size());
    }

    private List<String> afterStraightRun(long events) throws SQLException {
        SimulationRun run = store.open(RandomTrading.setup("check"), store.findMarketData("market").orElseThrow());
        RandomTrading.trade(run, events);
        run.save();
        return db.everythingSavedFor(run.accountId());
    }

    @Test
    void misuseIsRefused() throws SQLException {
        long data = store.importMarketData("market", RandomTrading.market(5, 5));
        SimulationRun run = store.open(RandomTrading.setup("a"), data);
        assertThrows(IllegalStateException.class, () -> run.submit(ES, SimOrder.market(1, run.accountId(), Side.BUY, 1)));
        run.step();
        assertThrows(IllegalArgumentException.class, () -> run.submit(ES, SimOrder.market(9, run.accountId(), Side.BUY, 1)));
        run.finish();
        assertThrows(IllegalStateException.class, run::step);
        assertThrows(SQLException.class, () -> store.open(RandomTrading.setup("a"), data)); // name taken
        assertThrows(IllegalArgumentException.class, () -> store.resume(12345));
        assertFalse(store.findAccount("nobody").isPresent());
    }

    @Test
    void accountsFromOlderRulesAreLeftAloneAndExplained() throws SQLException {
        long id = tradedAccount();
        db.sql("UPDATE account SET rules_version = 1");
        List<String> before = db.everythingSavedFor(id);
        ResumeMismatchException e = assertThrows(ResumeMismatchException.class, () -> store.resume(id));
        assertTrue(e.getMessage().contains("\"traded\" was traded in another version"), e.getMessage());
        assertEquals(before, db.everythingSavedFor(id));
    }

    private long tradedAccount() throws SQLException {
        long data = store.importMarketData("market", RandomTrading.market(1_200, 5));
        SimulationRun run = store.open(RandomTrading.setup("traded"), data);
        RandomTrading.trade(run, 3_000);
        run.save();
        return run.accountId();
    }
}

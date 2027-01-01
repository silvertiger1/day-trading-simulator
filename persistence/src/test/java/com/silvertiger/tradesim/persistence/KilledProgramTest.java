package com.silvertiger.tradesim.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kills a real program in the middle of a save, the way a power cut would, and starts it again. Suggested by Shahryar
 * Yeganeh.
 */
class KilledProgramTest {

    /** Every table a save writes to after the account itself, in the order it gets to them. */
    private static final List<String> TABLES = List.of("simulated_order", "account_command", "simulated_fill", "position_lot",
            "fill_lot_consumption", "portfolio_position", "margin_call");

    @Test
    @Timeout(180)
    void killedInTheMiddleOfASaveItLosesNothingThatWasSaved() throws Exception {
        try (TestDatabase db = new TestDatabase()) {
            SimulationStore store = new SimulationStore(db.dataSource);
            long data = store.importMarketData("market", RandomTrading.market(5_000, 5));
            SimulationRun straight = store.open(RandomTrading.setup("straight"), data);
            RandomTrading.trade(straight, Long.MAX_VALUE);
            straight.finish();
            straight.save();

            long id = store.open(RandomTrading.setup("killed"), data).accountId();
            int halfSaved = 0;
            for (String table : TABLES) {
                killWhileWritingTo(table, db, id);
                halfSaved++;
            }
            // And at moments nobody chose: while trading, saving, or in between.
            SplittableRandom rng = new SplittableRandom(3);
            int anywhere = 0;
            for (int i = 0; i < 5; i++) {
                Process p = start(db, id);
                try (BufferedReader out = output(p)) {
                    assertTrue(out.readLine().startsWith("resumed"));
                    Thread.sleep(rng.nextInt(60));
                    kill(p);
                }
                if (db.count("SELECT count(*) FROM account WHERE finished AND id = " + id) == 1) break;
                anywhere++;
                store.resume(id); // checks every saved result
            }
            if (db.count("SELECT count(*) FROM account WHERE finished AND id = " + id) == 0) {
                Process last = start(db, id);
                try (BufferedReader out = output(last)) {
                    while (out.readLine() != null) { }
                }
                assertEquals(0, last.waitFor());
            }

            assertEquals(db.everythingSavedFor(straight.accountId()), db.everythingSavedFor(id));
            System.out.printf("killed: %d times in the middle of a save, %d at random moments, and every row still matches%n", halfSaved, anywhere);
        }
    }

    /**
     * Locks the table from here, so the program's first save that writes to it stops there, with everything before it
     * written but not committed. That makes "halfway" certain rather than lucky.
     */
    private static void killWhileWritingTo(String table, TestDatabase db, long id) throws Exception {
        try (Connection c = db.dataSource.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("LOCK TABLE " + table + " IN SHARE MODE"); // others can still read it, but not write to it
            Process p = start(db, id);
            try {
                String blocked = " FROM pg_locks w WHERE NOT w.granted AND w.relation = '" + table + "'::regclass";
                while (db.count("SELECT count(*)" + blocked) == 0) {
                    assertTrue(p.isAlive(), "the program ended before it saved anything to " + table);
                    Thread.sleep(5);
                }
                assertEquals(1, db.count("SELECT count(*) FROM pg_locks WHERE granted AND relation = 'account'::regclass"
                        + " AND mode = 'RowExclusiveLock' AND pid = (SELECT w.pid" + blocked + ")"),
                        "by now the account has been written to, and that must still be uncommitted");
                List<String> lastSave = db.everythingSavedFor(id);
                kill(p);
                c.rollback(); // lets go of the table. The dead program's half a save must now come to nothing
                while (db.count("SELECT count(*) FROM pg_locks WHERE relation = 'account'::regclass AND mode = 'RowExclusiveLock'") > 0) {
                    Thread.sleep(5);
                }
                assertEquals(lastSave, db.everythingSavedFor(id), "killed while writing to " + table);
            } finally {
                p.destroyForcibly();
            }
        }
    }

    private static Process start(TestDatabase db, long accountId) throws IOException {
        ProcessBuilder b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                TraderProcess.class.getName(), Long.toString(accountId));
        b.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        b.environment().put("TRADESIM_DB_URL", db.dataSource.getUrl());
        b.redirectError(ProcessBuilder.Redirect.DISCARD);
        return b.start();
    }

    private static BufferedReader output(Process p) {
        return new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
    }

    /** No shutdown hooks, no finally blocks: the operating system just stops it. */
    private static void kill(Process p) throws InterruptedException {
        p.destroyForcibly();
        p.waitFor();
    }
}

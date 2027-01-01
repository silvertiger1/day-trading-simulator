package com.silvertiger.tradesim.persistence;

import javax.sql.DataSource;

/**
 * A program of its own for {@link KilledProgramTest} to kill: it resumes an account, trades to the end of the data and saves
 * every few hundred events. It has no idea that it is being tested, and no chance to tidy up.
 */
final class TraderProcess {

    public static void main(String[] args) throws Exception {
        DataSource db = Database.fromEnvironment();
        SimulationRun run = new SimulationStore(db).resume(Long.parseLong(args[0]));
        System.out.println("resumed " + run.eventCursor());
        boolean more = true;
        while (more) {
            more = RandomTrading.trade(run, run.eventCursor() + 400);
            if (!more) run.finish();
            run.save();
            System.out.println("saved " + run.eventCursor());
        }
    }
}

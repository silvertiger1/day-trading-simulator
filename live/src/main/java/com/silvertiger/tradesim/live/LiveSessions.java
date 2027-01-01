package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.persistence.AccountSetup;
import com.silvertiger.tradesim.persistence.Database;
import com.silvertiger.tradesim.persistence.LatencySettings;
import com.silvertiger.tradesim.persistence.MarketEvent;
import com.silvertiger.tradesim.persistence.ResumeMismatchException;
import com.silvertiger.tradesim.persistence.SimulationRun;
import com.silvertiger.tradesim.persistence.SimulationStore;
import com.silvertiger.tradesim.persistence.SimulationStore.MarketDataSet;
import com.silvertiger.tradesim.persistence.SimulationStore.SavedAccount;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static com.silvertiger.tradesim.accounting.CmeInstruments.NQ;

/** The accounts open in this program. Knows nothing about the web. */
public final class LiveSessions implements AutoCloseable {

    /** Invented data, safe to show anyone. */
    static final String PRACTICE = "practice-market";

    // Examples, not advice. Real margins and fees come from a broker and change often.
    private static final long STARTING_CASH = 10_000_000;
    private static final MarginSpec MARGIN = new MarginSpec(2_500_000, 2_200_000);
    private static final long FEE = 225;
    private static final RiskLimits LIMITS = new RiskLimits(10, 20, 20, 1_000_000);
    private static final LatencySettings LATENCY = new LatencySettings(20_000_000, 20_000_000, 5_000_000, 1);

    private final DataSource database;
    private final SimulationStore store;
    private final Consumer<AccountView> screen;
    private final Map<Long, LiveAccount> open = new TreeMap<>();
    private boolean closed;

    public LiveSessions(DataSource database, Consumer<AccountView> screen) {
        this.database = database;
        this.store = new SimulationStore(database);
        this.screen = screen;
    }

    /** Brings the tables up to date and makes sure there is something to practise on. */
    public void prepare(int practiceMinutes) throws SQLException {
        Database.migrate(database);
        if (store.findMarketData(PRACTICE).isPresent()) return;
        long start = Instant.parse("2026-01-05T14:30:00Z").getEpochSecond() * 1_000_000_000L;
        List<MarketEvent> events = new ArrayList<>(SyntheticMarket.generate(ES, start, practiceMinutes * 60, 30, 24_000, 7));
        events.addAll(SyntheticMarket.generate(NQ, start, practiceMinutes * 60, 30, 80_000, 11));
        events.sort(Comparator.comparingLong(e -> e.event().tsNanos()));
        store.importMarketData(PRACTICE, events);
    }

    public List<MarketDataSet> dataSets() throws SQLException { return store.marketDataSets(); }

    public List<SavedAccount> accounts() throws SQLException { return store.accounts(); }

    /** Opens a new account at the start of a data set, paused. */
    public synchronized LiveAccount start(String dataSet) throws SQLException {
        requireOpen();
        MarketDataSet data = store.marketDataSets().stream().filter(d -> d.name().equals(dataSet)).findFirst()
                .orElseThrow(() -> new Refused("There is no market data called " + dataSet));
        if (data.eventCount() == 0) throw new Refused(dataSet + " is empty");
        Set<String> taken = new HashSet<>();
        for (SavedAccount a : store.accounts()) taken.add(a.name());
        int n = 1;
        while (taken.contains(dataSet + " " + n)) n++;
        List<AccountSetup.Session> sessions = new ArrayList<>();
        for (InstrumentSpec i : store.instrumentsIn(data.id())) sessions.add(new AccountSetup.Session(i, MARGIN, FEE, LATENCY));
        AccountSetup setup = new AccountSetup(dataSet + " " + n, STARTING_CASH, LIMITS, sessions);
        return live(store.open(setup, data.id()), setup.name(), data);
    }

    /** Opens a saved account where it left off, paused. Returns the open one if it already is. */
    public synchronized LiveAccount resume(long accountId) throws SQLException {
        requireOpen();
        LiveAccount already = open.get(accountId);
        if (already != null && !already.isStopped()) return already;
        SavedAccount saved = store.accounts().stream().filter(a -> a.id() == accountId).findFirst()
                .orElseThrow(() -> new Refused("There is no account " + accountId));
        try {
            return live(store.resume(accountId), saved.name(), saved.data());
        } catch (ResumeMismatchException e) {
            throw new Refused("Can't open this session: " + e.getMessage());
        }
    }

    public synchronized LiveAccount get(long accountId) {
        LiveAccount a = open.get(accountId);
        if (a == null) throw new Refused("That account isn't open. Open it from the list first");
        return a;
    }

    /** Saves and closes every account. */
    @Override public synchronized void close() {
        closed = true;
        for (LiveAccount a : open.values()) a.close();
        open.clear();
    }

    private LiveAccount live(SimulationRun run, String name, MarketDataSet data) throws SQLException {
        LiveAccount a = new LiveAccount(run, name, data.name(), data.eventCount(), data.name().equals(PRACTICE), screen);
        open.put(a.accountId(), a);
        return a;
    }

    private void requireOpen() {
        if (closed) throw new Refused("The simulator is shutting down");
    }
}

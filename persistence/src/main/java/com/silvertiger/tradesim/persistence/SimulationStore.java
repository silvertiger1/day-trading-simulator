package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;

/** Stores market data and opens, saves and resumes accounts. Call {@link Database#migrate} first. */
public final class SimulationStore {

    private static final int BATCH = 5_000;

    /** Goes up when a change to the engine's rules would give saved accounts different results. */
    private static final int RULES_VERSION = 2;

    private final DataSource dataSource;

    public SimulationStore(DataSource dataSource) { this.dataSource = Objects.requireNonNull(dataSource); }

    // ======================================================================================
    // Market data
    // ======================================================================================

    /** Saves a data set in replay order. All or nothing. Returns its id. */
    public long importMarketData(String name, Iterable<MarketEvent> events) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            long id;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO market_data_set (name, event_count) VALUES (?, 0) RETURNING id")) {
                ps.setString(1, name);
                id = singleLong(ps);
            }
            long seq = 0, lastTs = Long.MIN_VALUE;
            Set<InstrumentSpec> known = new LinkedHashSet<>();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO market_data_event (data_set_id, seq, instrument_id, ts,"
                    + " kind, order_id, side, price_ticks, qty) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (MarketEvent e : events) {
                    if (known.add(e.instrument())) saveInstrument(c, e.instrument());
                    long ts = e.event().tsNanos();
                    if (ts < lastTs) throw new IllegalArgumentException("event " + (seq + 1) + " goes back in time: " + e);
                    lastTs = ts;
                    ps.setLong(1, id);
                    ps.setLong(2, ++seq);
                    ps.setLong(3, e.instrument().id());
                    ps.setLong(4, ts);
                    switch (e.event()) {
                        case RealMarketEvent.Add a -> bind(ps, "ADD", a.orderId(), a.side(), a.priceTicks(), a.qty());
                        case RealMarketEvent.Modify m -> bind(ps, "MODIFY", m.orderId(), null, m.priceTicks(), m.qty());
                        case RealMarketEvent.Delete d -> bind(ps, "DELETE", d.orderId(), null, null, null);
                        case RealMarketEvent.Trade t -> bind(ps, "TRADE", null, t.aggressor(), t.priceTicks(), t.qty());
                        case RealMarketEvent.Clear x -> bind(ps, "CLEAR", null, null, null, null);
                    }
                    ps.addBatch();
                    if (seq % BATCH == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE market_data_set SET event_count = ? WHERE id = ?")) {
                ps.setLong(1, seq);
                ps.setLong(2, id);
                ps.executeUpdate();
            }
            c.commit();
            return id;
        }
    }

    private static void bind(PreparedStatement ps, String kind, Long orderId, Side side, Long price, Long qty) throws SQLException {
        ps.setString(5, kind);
        ps.setObject(6, orderId, Types.BIGINT);
        ps.setString(7, side == null ? null : side.name());
        ps.setObject(8, price, Types.BIGINT);
        ps.setObject(9, qty, Types.BIGINT);
    }

    /** Up to {@code limit} events after {@code afterSeq}. */
    List<MarketEvent> readEvents(long dataSetId, long afterSeq, int limit, Map<Long, InstrumentSpec> instruments)
            throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT instrument_id, ts, kind, order_id, side, price_ticks, qty FROM market_data_event"
                        + " WHERE data_set_id = ? AND seq > ? ORDER BY seq LIMIT ?")) {
            ps.setLong(1, dataSetId);
            ps.setLong(2, afterSeq);
            ps.setInt(3, limit);
            List<MarketEvent> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long ts = rs.getLong(2), order = rs.getLong(4), price = rs.getLong(6), qty = rs.getLong(7);
                    Side side = rs.getString(5) == null ? null : Side.valueOf(rs.getString(5));
                    out.add(new MarketEvent(instruments.get(rs.getLong(1)), switch (rs.getString(3)) {
                        case "ADD" -> new RealMarketEvent.Add(ts, order, side, price, qty);
                        case "MODIFY" -> new RealMarketEvent.Modify(ts, order, price, qty);
                        case "DELETE" -> new RealMarketEvent.Delete(ts, order);
                        case "TRADE" -> new RealMarketEvent.Trade(ts, side, price, qty);
                        case "CLEAR" -> new RealMarketEvent.Clear(ts);
                        default -> throw new IllegalStateException("unknown event kind " + rs.getString(3));
                    }));
                }
            }
            return out;
        }
    }

    /** Shows {@code reader} every event of one instrument in order, without opening an account. */
    public void forEachEvent(long dataSetId, InstrumentSpec instrument, Consumer<RealMarketEvent> reader) throws SQLException {
        long done = 0;
        List<MarketEvent> page;
        while (!(page = readEvents(dataSetId, done, 10_000, Map.of(instrument.id(), instrument))).isEmpty()) {
            done += page.size();
            for (MarketEvent e : page) if (e.instrument() != null) reader.accept(e.event());
        }
    }

    private static void saveInstrument(Connection c, InstrumentSpec i) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO instrument (id, symbol, tick_size, contract_multiplier)"
                + " VALUES (?, ?, ?, ?) ON CONFLICT (id) DO NOTHING")) {
            ps.setLong(1, i.id());
            ps.setString(2, i.symbol());
            ps.setBigDecimal(3, i.tickSize());
            ps.setBigDecimal(4, i.contractMultiplier());
            ps.executeUpdate();
        }
        InstrumentSpec saved = readInstrument(c, i.id());
        if (!saved.symbol().equals(i.symbol()) || saved.tickSize().compareTo(i.tickSize()) != 0
                || saved.contractMultiplier().compareTo(i.contractMultiplier()) != 0) {
            throw new IllegalArgumentException("instrument " + i.id() + " is already saved with different terms: " + saved);
        }
    }

    private static InstrumentSpec readInstrument(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT symbol, tick_size, contract_multiplier FROM instrument WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new InstrumentSpec(id, rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3));
            }
        }
    }

    /** A stored data set. */
    public record MarketDataSet(long id, String name, long eventCount) { }

    public List<MarketDataSet> marketDataSets() throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, event_count FROM market_data_set ORDER BY id"); ResultSet rs = ps.executeQuery()) {
            List<MarketDataSet> out = new ArrayList<>();
            while (rs.next()) out.add(new MarketDataSet(rs.getLong(1), rs.getString(2), rs.getLong(3)));
            return out;
        }
    }

    /** What a data set covers, in instrument order. */
    public List<InstrumentSpec> instrumentsIn(long dataSetId) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT DISTINCT instrument_id FROM market_data_event WHERE data_set_id = ? ORDER BY 1")) {
                ps.setLong(1, dataSetId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) ids.add(rs.getLong(1));
                }
            }
            List<InstrumentSpec> out = new ArrayList<>();
            for (long id : ids) out.add(readInstrument(c, id));
            return out;
        }
    }

    // ======================================================================================
    // Accounts
    // ======================================================================================

    /** Opens a new account at the start of a data set. */
    public SimulationRun open(AccountSetup setup, long dataSetId) throws SQLException {
        long id;
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO account (user_id, name, data_set_id,"
                    + " starting_cash_cents, cash_cents, rules_version) SELECT id, ?, ?, ?, ?, ? FROM app_user WHERE name = 'local' RETURNING id")) {
                ps.setString(1, setup.name());
                ps.setLong(2, dataSetId);
                ps.setLong(3, setup.startingCashCents());
                ps.setLong(4, setup.startingCashCents());
                ps.setInt(5, RULES_VERSION);
                id = singleLong(ps);
            }
            RiskLimits l = setup.limits();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO risk_limit VALUES (?, ?, ?, ?, ?)")) {
                ps.setLong(1, id);
                ps.setLong(2, l.maxOrderSize());
                ps.setLong(3, l.maxPositionSize());
                ps.setInt(4, l.maxOpenOrders());
                ps.setLong(5, l.dailyLossLimitCents());
                ps.executeUpdate();
            }
            int ordinal = 0;
            for (AccountSetup.Session s : setup.sessions()) {
                saveInstrument(c, s.instrument());
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO session VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    long[] v = {id, s.instrument().id(), ordinal++, s.margin().initialCents(), s.margin().maintenanceCents(),
                            s.feeCentsPerContract(), s.latency().entryNanos(), s.latency().cancelNanos(),
                            s.latency().jitterNanos(), s.latency().seed(), s.margin().liquidationBufferCents(),
                            s.markRules().maxSpreadTicks(), s.markRules().holdNanos()};
                    for (int i = 0; i < v.length; i++) ps.setLong(i + 1, v[i]);
                    ps.executeUpdate();
                }
            }
            c.commit();
        }
        return resume(id);
    }

    /** An account as it was at its last save. */
    public record SavedAccount(long id, String name, MarketDataSet data, long eventCursor, long equityCents,
                               long startingCashCents, boolean finished) { }

    /** Every saved account, most recently saved first. */
    public List<SavedAccount> accounts() throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT a.id, a.name, d.id, d.name, d.event_count, a.event_cursor, a.cash_cents + a.unrealized_pnl_cents,"
                        + " a.starting_cash_cents, a.finished FROM account a JOIN market_data_set d ON d.id = a.data_set_id"
                        + " ORDER BY a.saved_at DESC NULLS LAST, a.id DESC"); ResultSet rs = ps.executeQuery()) {
            List<SavedAccount> out = new ArrayList<>();
            while (rs.next()) {
                out.add(new SavedAccount(rs.getLong(1), rs.getString(2),
                        new MarketDataSet(rs.getLong(3), rs.getString(4), rs.getLong(5)), rs.getLong(6), rs.getLong(7),
                        rs.getLong(8), rs.getBoolean(9)));
            }
            return out;
        }
    }

    public OptionalLong findAccount(String name) throws SQLException {
        return find("SELECT a.id FROM account a JOIN app_user u ON u.id = a.user_id WHERE u.name = 'local' AND a.name = ?", name);
    }

    public OptionalLong findMarketData(String name) throws SQLException {
        return find("SELECT id FROM market_data_set WHERE name = ?", name);
    }

    /**
     * Rebuilds an account exactly as it was at its last save, down to the place in the queue of each resting order,
     * by replaying its saved inputs. The result is then checked against the saved results.
     *
     * @throws ResumeMismatchException if they differ, or if the account was traded under older rules
     */
    public SimulationRun resume(long accountId) throws SQLException {
        AccountSetup setup;
        long dataSetId;
        try (Connection c = dataSource.getConnection()) {
            requireCurrentRules(c, accountId);
            List<AccountSetup.Session> sessions = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM session WHERE account_id = ? ORDER BY ordinal")) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        sessions.add(new AccountSetup.Session(readInstrument(c, rs.getLong("instrument_id")),
                                new MarginSpec(rs.getLong("initial_margin_cents"), rs.getLong("maintenance_margin_cents"),
                                        rs.getLong("liquidation_buffer_cents")),
                                new MarkRules(rs.getLong("mark_max_spread_ticks"), rs.getLong("mark_hold_nanos")),
                                rs.getLong("fee_cents_per_contract"),
                                new LatencySettings(rs.getLong("latency_entry_nanos"), rs.getLong("latency_cancel_nanos"),
                                        rs.getLong("latency_jitter_nanos"), rs.getLong("latency_seed"))));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT a.name, a.data_set_id, a.starting_cash_cents, r.* FROM account a"
                            + " JOIN risk_limit r ON r.account_id = a.id WHERE a.id = ?")) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    dataSetId = rs.getLong("data_set_id");
                    setup = new AccountSetup(rs.getString("name"), rs.getLong("starting_cash_cents"),
                            new RiskLimits(rs.getLong("max_order_size"), rs.getLong("max_position_size"),
                                    rs.getInt("max_open_orders"), rs.getLong("daily_loss_limit_cents")), sessions);
                }
            }
        }
        SimulationRun run = new SimulationRun(this, dataSource, accountId, dataSetId, setup);
        run.rebuild();
        return run;
    }

    private static void requireCurrentRules(Connection c, long accountId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT name, rules_version FROM account WHERE id = ?")) {
            ps.setLong(1, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("no account " + accountId);
                if (rs.getInt(2) != RULES_VERSION) {
                    throw new ResumeMismatchException("\"" + rs.getString(1) + "\" was traded in another version of the simulator, with"
                            + " different margin rules, so it can't be opened in this one. Its results are still in the database");
                }
            }
        }
    }

    private OptionalLong find(String sql, String name) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        }
    }

    private static long singleLong(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) throw new SQLException("expected a row");
            return rs.getLong(1);
        }
    }
}

package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.AccountListener;
import com.silvertiger.tradesim.account.AccountService;
import com.silvertiger.tradesim.account.AccountSnapshot;
import com.silvertiger.tradesim.account.MarginCall;
import com.silvertiger.tradesim.account.TradingSession;
import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.accounting.LotConsumption;
import com.silvertiger.tradesim.accounting.PortfolioPosition;
import com.silvertiger.tradesim.accounting.PositionLot;
import com.silvertiger.tradesim.matching.OrderType;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.BookView;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * One account being traded through a stored data set. Step the market forward, send orders, and {@link #save} when you
 * like. Work since the last save is lost if the program stops; the last save never is, because each one is a single
 * transaction.
 *
 * <p>Orders and cancels happen at the current replay time, after the last event applied. Not thread-safe.
 */
public final class SimulationRun {

    private static final int PAGE = 10_000;
    private static final int RECENT = 40;

    /** An order and what it trades. The order is live: it changes as the replay moves on. */
    public record PlacedOrder(SimOrder order, InstrumentSpec instrument) { }

    private enum Kind { SUBMIT, CANCEL, NEW_DAY, FINISH }

    private record Command(long afterEvent, Kind kind, Long orderId) { }

    /** An order with the details that have to be captured before the engine changes them. */
    private record TrackedOrder(SimOrder order, InstrumentSpec instrument, Long originalTrigger) { }

    private record FeeFill(BookedFill booked, long feeCents) { }

    private final SimulationStore store;
    private final DataSource dataSource;
    private final long accountId;
    private final long dataSetId;
    private final AccountService account;
    private final Map<Long, InstrumentSpec> instruments = new HashMap<>();
    private final Map<Long, TradingSession> sessions = new LinkedHashMap<>();
    private final Map<Long, BookView> books = new HashMap<>();
    private final LinkedHashMap<Long, TrackedOrder> orders = new LinkedHashMap<>(); // in the order they were sent
    private final Map<Long, ArrayDeque<RealMarketEvent.Trade>> recentTrades = new HashMap<>();
    private final ArrayDeque<BookedFill> recentFills = new ArrayDeque<>();

    // Results produced since the last save.
    private final List<Command> newCommands = new ArrayList<>();
    private final Map<Long, TrackedOrder> changedOrders = new LinkedHashMap<>();
    private final List<FeeFill> newFills = new ArrayList<>();
    private final List<MarginCall> newMarginCalls = new ArrayList<>();

    private List<MarketEvent> page = List.of();
    private int pagePos;
    private long eventCursor;
    private long commandCount;
    private long version;
    private long clock;
    private long nextOrderId = 1;
    private long fillCount;
    private boolean finished;

    SimulationRun(SimulationStore store, DataSource dataSource, long accountId, long dataSetId, AccountSetup setup) {
        this.store = store;
        this.dataSource = dataSource;
        this.accountId = accountId;
        this.dataSetId = dataSetId;
        this.account = new AccountService(accountId, setup.startingCashCents(), setup.limits(), new Recorder());
        for (AccountSetup.Session s : setup.sessions()) {
            instruments.put(s.instrument().id(), s.instrument());
            L3Book book = new L3Book();
            books.put(s.instrument().id(), book);
            sessions.put(s.instrument().id(), account.openSession(s.instrument(), s.margin(), s.markRules(),
                    s.feeCentsPerContract(), book, s.latency().toModel()));
        }
    }

    // ======================================================================================
    // Trading
    // ======================================================================================

    /** Applies the next market event. Returns it, or null at the end of the data. */
    public MarketEvent step() throws SQLException {
        requireOpen();
        if (!loadPage()) return null;
        MarketEvent e = page.get(pagePos);
        if (e.instrument() != null) { // null: not traded by this account
            sessions.get(e.instrument().id()).onMarketEvent(e.event());
            if (e.event() instanceof RealMarketEvent.Trade t) {
                remember(recentTrades.computeIfAbsent(e.instrument().id(), id -> new ArrayDeque<>()), t);
            }
        }
        pagePos++;
        eventCursor++;
        clock = e.event().tsNanos();
        return e;
    }

    /**
     * Applies every event that shares the next timestamp. Real feeds describe one market event in several records, so
     * this is how to follow real data: between instants the book is always complete.
     *
     * @return how many events were applied; 0 at the end of the data
     */
    public int stepInstant() throws SQLException {
        MarketEvent first = step();
        if (first == null) return 0;
        int n = 1;
        while (nextTimestampIs(first.event().tsNanos())) {
            step();
            n++;
        }
        return n;
    }

    private boolean nextTimestampIs(long ts) throws SQLException {
        return loadPage() && page.get(pagePos).event().tsNanos() == ts;
    }

    /** Makes sure the next event is in memory. False at the end of the data. */
    private boolean loadPage() throws SQLException {
        if (pagePos == page.size()) {
            page = store.readEvents(dataSetId, eventCursor, PAGE, instruments);
            pagePos = 0;
        }
        return !page.isEmpty();
    }

    private static <T> void remember(ArrayDeque<T> recent, T item) {
        recent.addFirst(item);
        if (recent.size() > RECENT) recent.removeLast();
    }

    /** When the next market event happens, or empty at the end of the data. */
    public OptionalLong nextEventTime() throws SQLException {
        return loadPage() ? OptionalLong.of(page.get(pagePos).event().tsNanos()) : OptionalLong.empty();
    }

    /** The id to give the next order. */
    public long nextOrderId() { return nextOrderId; }

    /** Sends an order now. Returns false if risk limits refused it; the reason is on the order. */
    public boolean submit(InstrumentSpec instrument, SimOrder order) {
        requireStarted();
        TradingSession session = Objects.requireNonNull(sessions.get(instrument.id()), "not traded by this account");
        if (order.id() != nextOrderId) throw new IllegalArgumentException("expected order id " + nextOrderId + ", got " + order.id());
        orders.put(order.id(), new TrackedOrder(order, instrument, order.triggerPrice()));
        boolean sent;
        try {
            sent = session.submit(order, clock);
        } catch (RuntimeException e) {
            orders.remove(order.id());
            throw e;
        }
        nextOrderId++;
        record(Kind.SUBMIT, order.id());
        return sent;
    }

    /** Sends a cancel now. Returns false if there is nothing to cancel. */
    public boolean cancel(long orderId) {
        requireStarted();
        TrackedOrder o = orders.get(orderId);
        if (o == null) return false;
        record(Kind.CANCEL, orderId);
        return sessions.get(o.instrument().id()).cancel(orderId, clock);
    }

    public void startNewDay() {
        requireOpen();
        account.startNewDay();
        record(Kind.NEW_DAY, null);
    }

    /** Ends the replay: runs anything still scheduled. Nothing can be traded afterwards. */
    public void finish() {
        requireOpen();
        account.finish();
        finished = true;
        record(Kind.FINISH, null);
    }

    public AccountSnapshot snapshot() { return account.snapshot(); }

    public TradingSession session(InstrumentSpec instrument) { return sessions.get(instrument.id()); }

    /** The real order book, read-only. */
    public BookView book(InstrumentSpec instrument) { return books.get(instrument.id()); }

    /** Time of the last event applied, in nanoseconds since 1970 UTC. */
    public long clock() { return clock; }

    public List<PositionLot> openLots(InstrumentSpec instrument) { return account.ledger().openLots(accountId, instrument); }

    public long accountId() { return accountId; }

    public List<InstrumentSpec> instruments() { return sessions.values().stream().map(TradingSession::instrument).toList(); }

    /** The latest market trades, newest first. */
    public List<RealMarketEvent.Trade> recentTrades(InstrumentSpec instrument) {
        ArrayDeque<RealMarketEvent.Trade> t = recentTrades.get(instrument.id());
        return t == null ? List.of() : List.copyOf(t);
    }

    /** This account's latest fills, newest first. */
    public List<BookedFill> recentFills() { return List.copyOf(recentFills); }

    /** This account's latest orders, newest first, including any the broker sent to close a position. */
    public List<PlacedOrder> recentOrders(int limit) {
        return orders.sequencedValues().reversed().stream().limit(limit)
                .map(t -> new PlacedOrder(t.order(), t.instrument())).toList();
    }

    /** How many market events have been applied. */
    public long eventCursor() { return eventCursor; }

    public boolean isFinished() { return finished; }

    private void record(Kind kind, Long orderId) {
        newCommands.add(new Command(eventCursor, kind, orderId));
        commandCount++;
    }

    private void requireOpen() {
        if (finished) throw new IllegalStateException("this replay has finished");
    }

    private void requireStarted() {
        requireOpen();
        if (eventCursor == 0) throw new IllegalStateException("step to the first market event before trading");
    }

    private final class Recorder implements AccountListener {
        @Override public void onFill(BookedFill fill, long feeCents) {
            newFills.add(new FeeFill(fill, feeCents));
            remember(recentFills, fill);
            fillCount++;
            changed(fill.fill().orderId());
        }

        @Override public void onOrderUpdated(SimOrder order) {
            // A liquidation order is first seen here, just after the margin call that announced it.
            orders.computeIfAbsent(order.id(), id -> new TrackedOrder(order,
                    newMarginCalls.get(newMarginCalls.size() - 1).instrument(), order.triggerPrice()));
            changed(order.id());
        }

        @Override public void onMarginCall(MarginCall call) { newMarginCalls.add(call); }

        private void changed(long orderId) {
            TrackedOrder o = orders.get(orderId);
            if (o != null) changedOrders.put(orderId, o);
        }
    }

    // ======================================================================================
    // Save
    // ======================================================================================

    /**
     * Saves everything since the last save in one transaction. If it throws, the database is unchanged and nothing is
     * forgotten here, so it can be tried again.
     */
    public void save() throws SQLException {
        // Queue positions move without an order update, so refresh every order still working.
        for (TradingSession s : sessions.values()) {
            for (SimOrder o : s.workingOrders()) changedOrders.put(o.id(), orders.get(o.id()));
        }
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            saveAccount(c);
            saveOrders(c);
            saveCommands(c);
            saveFills(c);
            savePositions(c);
            saveMarginCalls(c);
            c.commit();
        }
        version++;
        forgetSaved();
    }

    private void forgetSaved() {
        newCommands.clear();
        changedOrders.clear();
        newFills.clear();
        newMarginCalls.clear();
    }

    private void saveAccount(Connection c) throws SQLException {
        AccountSnapshot a = snapshot();
        try (PreparedStatement ps = c.prepareStatement("UPDATE account SET event_cursor = ?, command_count = ?, finished = ?,"
                + " version = version + 1, cash_cents = ?, realized_pnl_cents = ?, fees_cents = ?, unrealized_pnl_cents = ?,"
                + " margin_used_cents = ?, margin_reserved_cents = ?, saved_at = now() WHERE id = ? AND version = ?")) {
            ps.setLong(1, eventCursor);
            ps.setLong(2, commandCount);
            ps.setBoolean(3, finished);
            ps.setLong(4, a.cashCents());
            ps.setLong(5, a.realizedPnlCents());
            ps.setLong(6, a.feesCents());
            ps.setLong(7, a.unrealizedPnlCents());
            ps.setLong(8, a.marginUsedCents());
            ps.setLong(9, a.marginReservedCents());
            ps.setLong(10, accountId);
            ps.setLong(11, version);
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("account " + accountId + " was saved by another program since it was loaded here");
            }
        }
    }

    private void saveOrders(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO simulated_order (account_id, order_id, instrument_id, side,"
                + " order_type, qty, limit_price, trigger_price, trail_amount, submitted_ts, status, status_reason,"
                + " current_trigger_price, filled_qty, queue_ahead_qty) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (account_id, order_id) DO UPDATE SET status = EXCLUDED.status,"
                + " status_reason = EXCLUDED.status_reason, current_trigger_price = EXCLUDED.current_trigger_price,"
                + " filled_qty = EXCLUDED.filled_qty, queue_ahead_qty = EXCLUDED.queue_ahead_qty")) {
            for (TrackedOrder t : changedOrders.values()) {
                SimOrder o = t.order();
                ps.setLong(1, accountId);
                ps.setLong(2, o.id());
                ps.setLong(3, t.instrument().id());
                ps.setString(4, o.side().name());
                ps.setString(5, o.type().name());
                ps.setLong(6, o.qty());
                ps.setObject(7, o.limitPrice(), Types.BIGINT);
                ps.setObject(8, t.originalTrigger(), Types.BIGINT);
                ps.setObject(9, o.trailAmount(), Types.BIGINT);
                ps.setLong(10, o.submittedTs());
                ps.setString(11, o.status().name());
                ps.setString(12, o.statusReason());
                ps.setObject(13, o.triggerPrice(), Types.BIGINT);
                ps.setLong(14, o.filledQty());
                ps.setObject(15, queueAhead(t), Types.BIGINT);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private Long queueAhead(TrackedOrder t) {
        return sessions.get(t.instrument().id()).queueAheadQty(t.order().id()).orElse(null);
    }

    private void saveCommands(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO account_command VALUES (?, ?, ?, ?, ?)")) {
            long seq = commandCount - newCommands.size();
            for (Command cmd : newCommands) {
                ps.setLong(1, accountId);
                ps.setLong(2, ++seq);
                ps.setLong(3, cmd.afterEvent());
                ps.setString(4, cmd.kind().name());
                ps.setObject(5, cmd.orderId(), Types.BIGINT);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void saveFills(Connection c) throws SQLException {
        try (PreparedStatement fill = c.prepareStatement("INSERT INTO simulated_fill VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
             PreparedStatement lot = c.prepareStatement("INSERT INTO position_lot VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)");
             PreparedStatement used = c.prepareStatement("INSERT INTO fill_lot_consumption VALUES (?, ?, ?, ?, ?, ?)");
             PreparedStatement shrink = c.prepareStatement(
                     "UPDATE position_lot SET qty_remaining = qty_remaining - ? WHERE account_id = ? AND lot_id = ?")) {
            for (FeeFill ff : newFills) {
                BookedFill b = ff.booked();
                SimFill f = b.fill();
                fill.setLong(1, accountId);
                fill.setLong(2, b.fillId());
                fill.setLong(3, f.orderId());
                fill.setInt(4, f.fillSeq());
                fill.setLong(5, b.instrument().id());
                fill.setString(6, f.side().name());
                fill.setLong(7, f.priceTicks());
                fill.setLong(8, f.qty());
                fill.setLong(9, f.tsNanos());
                fill.setString(10, f.liquidity().name());
                fill.setLong(11, ff.feeCents());
                fill.addBatch();
                if (b.opened().isPresent()) {
                    PositionLot l = b.openedLot();
                    lot.setLong(1, accountId);
                    lot.setLong(2, l.id());
                    lot.setLong(3, l.instrumentId());
                    lot.setString(4, l.side().name());
                    lot.setLong(5, l.qtyOpened());
                    lot.setLong(6, l.qtyRemaining());
                    lot.setLong(7, l.entryPriceTicks());
                    lot.setLong(8, l.entryTs());
                    lot.setLong(9, l.originatingFillId());
                    lot.addBatch();
                }
                for (LotConsumption u : b.consumptions()) {
                    used.setLong(1, accountId);
                    used.setLong(2, u.id());
                    used.setLong(3, u.fillId());
                    used.setLong(4, u.lotId());
                    used.setLong(5, u.qtyConsumed());
                    used.setLong(6, u.realizedPnlCents());
                    used.addBatch();
                    shrink.setLong(1, u.qtyConsumed());
                    shrink.setLong(2, accountId);
                    shrink.setLong(3, u.lotId());
                    shrink.addBatch();
                }
            }
            fill.executeBatch();
            lot.executeBatch();
            used.executeBatch();
            shrink.executeBatch();
        }
    }

    private void savePositions(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO portfolio_position VALUES (?, ?, ?, ?)"
                + " ON CONFLICT (account_id, instrument_id) DO UPDATE SET qty = EXCLUDED.qty,"
                + " realized_pnl_cents = EXCLUDED.realized_pnl_cents")) {
            for (InstrumentSpec i : instruments.values()) {
                PortfolioPosition p = account.ledger().position(accountId, i);
                ps.setLong(1, accountId);
                ps.setLong(2, i.id());
                ps.setLong(3, p.qty());
                ps.setLong(4, p.realizedPnlCents());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void saveMarginCalls(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO margin_call VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (MarginCall m : newMarginCalls) {
                long[] v = {accountId, m.liquidationOrderId(), m.instrument().id(), m.tsNanos(), m.positionQty(),
                        m.equityCents(), m.maintenanceMarginCents(), m.closeQty(), m.mark().halfTicks()};
                for (int i = 0; i < v.length; i++) ps.setLong(i + 1, v[i]);
                ps.setString(v.length + 1, m.mark().basis().name());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    // ======================================================================================
    // Resume
    // ======================================================================================

    void rebuild() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ); // one consistent view of the save
            c.setAutoCommit(false);
            long targetEvents, targetCommands;
            try (PreparedStatement ps = c.prepareStatement("SELECT event_cursor, command_count, version FROM account WHERE id = ?")) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    targetEvents = rs.getLong(1);
                    targetCommands = rs.getLong(2);
                    version = rs.getLong(3);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT c.after_event, c.kind, c.order_id, o.* FROM account_command c"
                    + " LEFT JOIN simulated_order o ON o.account_id = c.account_id AND o.order_id = c.order_id"
                    + " WHERE c.account_id = ? ORDER BY c.seq")) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        stepTo(rs.getLong("after_event"));
                        switch (Kind.valueOf(rs.getString("kind"))) {
                            case SUBMIT -> submit(instruments.get(rs.getLong("instrument_id")), readOrder(rs));
                            case CANCEL -> cancel(rs.getLong(3));
                            case NEW_DAY -> startNewDay();
                            case FINISH -> finish();
                        }
                    }
                }
            }
            if (!finished) stepTo(targetEvents);
            expect("commands", targetCommands, commandCount);
            verify(c);
        }
        forgetSaved();
    }

    private void stepTo(long event) throws SQLException {
        while (eventCursor < event) {
            if (step() == null) throw new ResumeMismatchException("market data ends at event " + eventCursor + ", before " + event);
        }
    }

    private SimOrder readOrder(ResultSet rs) throws SQLException {
        long id = rs.getLong(3), qty = rs.getLong("qty");
        Side side = Side.valueOf(rs.getString("side"));
        long limit = rs.getLong("limit_price"), trigger = rs.getLong("trigger_price"), trail = rs.getLong("trail_amount");
        return switch (OrderType.valueOf(rs.getString("order_type"))) {
            case MARKET -> SimOrder.market(id, accountId, side, qty);
            case LIMIT -> SimOrder.limit(id, accountId, side, qty, limit);
            case IOC -> SimOrder.ioc(id, accountId, side, qty, limit);
            case FOK -> SimOrder.fok(id, accountId, side, qty, limit);
            case STOP -> SimOrder.stop(id, accountId, side, qty, trigger);
            case STOP_LIMIT -> SimOrder.stopLimit(id, accountId, side, qty, trigger, limit);
            case TRAILING_STOP -> SimOrder.trailingStop(id, accountId, side, qty, trail);
        };
    }

    /** Compares the rebuilt account with every saved result: money, margin, orders, fills and open lots. */
    private void verify(Connection c) throws SQLException {
        AccountSnapshot a = snapshot();
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM account WHERE id = ?")) {
            ps.setLong(1, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                expect("finished", rs.getBoolean("finished"), finished);
                expect("cash", rs.getLong("cash_cents"), a.cashCents());
                expect("realised P&L", rs.getLong("realized_pnl_cents"), a.realizedPnlCents());
                expect("fees", rs.getLong("fees_cents"), a.feesCents());
                expect("unrealised P&L", rs.getLong("unrealized_pnl_cents"), a.unrealizedPnlCents());
                expect("margin in use", rs.getLong("margin_used_cents"), a.marginUsedCents());
                expect("margin held for orders", rs.getLong("margin_reserved_cents"), a.marginReservedCents());
            }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM simulated_order WHERE account_id = ?")) {
            ps.setLong(1, accountId);
            long rows = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    long id = rs.getLong("order_id");
                    TrackedOrder t = orders.get(id);
                    if (t == null) throw new ResumeMismatchException("order " + id + " is saved but was not reproduced");
                    expect("status of order " + id, rs.getString("status"), t.order().status().name());
                    expect("filled quantity of order " + id, rs.getLong("filled_qty"), t.order().filledQty());
                    expect("trigger of order " + id, rs.getObject("current_trigger_price", Long.class), t.order().triggerPrice());
                    expect("queue position of order " + id, rs.getObject("queue_ahead_qty", Long.class), queueAhead(t));
                }
            }
            expect("number of orders", rows, (long) orders.size());
        }
        // newFills still holds every fill, because nothing is forgotten until the rebuild has been checked.
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM simulated_fill WHERE account_id = ? ORDER BY fill_id")) {
            ps.setLong(1, accountId);
            int i = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (i == newFills.size()) throw new ResumeMismatchException("more fills are saved than were reproduced");
                    FeeFill ff = newFills.get(i++);
                    SimFill f = ff.booked().fill();
                    String what = "fill " + ff.booked().fillId();
                    expect(what + " id", rs.getLong("fill_id"), ff.booked().fillId());
                    expect(what + " order", rs.getLong("order_id"), f.orderId());
                    expect(what + " price", rs.getLong("price_ticks"), f.priceTicks());
                    expect(what + " quantity", rs.getLong("qty"), f.qty());
                    expect(what + " time", rs.getLong("ts"), f.tsNanos());
                    expect(what + " fee", rs.getLong("fee_cents"), ff.feeCents());
                }
            }
            expect("number of fills", (long) i, fillCount);
        }
        Map<Long, Long> open = new HashMap<>();
        for (InstrumentSpec i : instruments.values()) openLots(i).forEach(l -> open.put(l.id(), l.qtyRemaining()));
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT lot_id, qty_remaining FROM position_lot WHERE account_id = ? AND qty_remaining > 0")) {
            ps.setLong(1, accountId);
            Map<Long, Long> saved = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) saved.put(rs.getLong(1), rs.getLong(2));
            }
            expect("open lots", saved, open);
        }
    }

    private static void expect(String what, Object saved, Object rebuilt) {
        if (!Objects.equals(saved, rebuilt)) {
            throw new ResumeMismatchException(what + ": saved " + saved + ", rebuilt " + rebuilt);
        }
    }
}

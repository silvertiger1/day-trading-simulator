package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.account.AccountSnapshot;
import com.silvertiger.tradesim.account.Mark;
import com.silvertiger.tradesim.account.TradingSession;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.accounting.PositionLot;
import com.silvertiger.tradesim.live.AccountView.State;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.BookView;
import com.silvertiger.tradesim.matching.market.PriceLevel;
import com.silvertiger.tradesim.persistence.SimulationRun;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One account being traded live. A single thread owns the {@link SimulationRun} and does everything to it: moving the
 * market, orders, cancels and saves. Everyone else puts a request in a queue and gets the answer in a future.
 *
 * <p>That is what makes the margin check safe. Checking buying power and reserving it can't be interleaved with another
 * order's check, however many arrive at once, and there are no locks to get wrong.
 */
public final class LiveAccount implements AutoCloseable {

    /** What happened to an order or cancel. {@code reason} explains a no. */
    public record Outcome(boolean accepted, Long orderId, String reason) { }

    static final int WAITING_ROOM = 4_096;
    private static final long PUBLISH_EVERY = 100_000_000L;  // 10 times a second is as fast as anyone can read
    private static final long SAVE_EVERY = 2_000_000_000L;
    private static final long MARKET_SLICE = 10_000_000L;    // then look for orders again
    private static final long TOO_FAR_BEHIND = 250_000_000L;
    private static final int LEVELS = 15;
    private static final int ORDERS_SHOWN = 40;

    private interface Work<T> { T run() throws SQLException; }

    private record Request<T>(Work<T> work, CompletableFuture<T> answer) { }

    private final SimulationRun run;
    private final String name;
    private final String dataSet;
    private final boolean practice;
    private final long eventCount;
    private final Consumer<AccountView> screen;
    private final BlockingQueue<Request<?>> requests = new ArrayBlockingQueue<>(WAITING_ROOM);
    private final Thread owner;
    private volatile boolean closing;
    private volatile boolean stopped;
    private volatile AccountView latest;

    // Everything below belongs to the owner thread.
    private State state;
    private double speed = 1;
    private long wallAnchor, marketAnchor;
    private long seq;
    private boolean unpublished = true, unsaved = true;
    private long lastPublish, lastSave;
    private String problem;
    private final Map<Long, Long> aheadAtJoin = new HashMap<>();
    private final Set<InstrumentSpec> closingPositions = new HashSet<>();

    /** @param screen given each new view, on the account's own thread. It must return quickly. */
    LiveAccount(SimulationRun run, String name, String dataSet, long eventCount, boolean practice, Consumer<AccountView> screen)
            throws SQLException {
        this.run = run;
        this.name = name;
        this.dataSet = dataSet;
        this.practice = practice;
        this.eventCount = eventCount;
        this.screen = screen;
        if (!run.isFinished() && run.eventCursor() == 0) run.stepInstant(); // the opening order book
        this.state = run.isFinished() ? State.FINISHED : State.PAUSED;
        this.lastPublish = this.lastSave = System.nanoTime();
        this.latest = view();
        this.owner = new Thread(this::loop, "account-" + run.accountId());
        owner.start();
    }

    // ======================================================================================
    // For any thread
    // ======================================================================================

    public long accountId() { return run.accountId(); }

    /** The most recent view. Never waits. */
    public AccountView latest() { return latest; }

    public CompletableFuture<Outcome> submit(OrderRequest r) {
        return ask(() -> {
            InstrumentSpec instrument = instrument(r.symbol());
            requireTradable();
            if (closingPositions.contains(instrument)) throw new Refused("Wait until your " + instrument.symbol() + " position has closed");
            SimOrder order = r.toOrder(run.nextOrderId(), run.accountId());
            boolean sent = run.submit(instrument, order);
            return new Outcome(sent, order.id(), sent ? null : order.statusReason());
        });
    }

    public CompletableFuture<Outcome> cancel(long orderId) {
        return ask(() -> {
            requireTradable();
            return run.cancel(orderId) ? new Outcome(true, orderId, null)
                    : new Outcome(false, orderId, "That order is already finished or being cancelled");
        });
    }

    /**
     * Cancels every order in an instrument, waits for them to go, then closes the position at market. If the program
     * stops while waiting, the cancels are remembered but the closing order isn't sent.
     */
    public CompletableFuture<Outcome> closePosition(String symbol) {
        return ask(() -> {
            InstrumentSpec instrument = instrument(symbol);
            requireTradable();
            for (SimOrder o : run.session(instrument).workingOrders()) run.cancel(o.id());
            closingPositions.add(instrument);
            finishClosingPositions();
            return new Outcome(true, null, null);
        });
    }

    public CompletableFuture<AccountView> play(double newSpeed) {
        if (!(newSpeed >= 0.1 && newSpeed <= 1_000)) throw new Refused("Speed must be between 0.1 and 1000");
        return ask(() -> {
            requireTradable();
            problem = null;
            if (state != State.PLAYING || speed != newSpeed) { // pressing Play twice mustn't hold the market back
                speed = newSpeed;
                state = State.PLAYING;
                anchor();
            }
            return view();
        });
    }

    public CompletableFuture<AccountView> pause() {
        return ask(() -> {
            if (state == State.PLAYING) state = State.PAUSED;
            save();
            return view();
        });
    }

    /** Moves the market forward by one event, however long it takes to come. */
    public CompletableFuture<AccountView> step() {
        return ask(() -> {
            requireTradable();
            state = State.PAUSED;
            stepOnce();
            return view();
        });
    }

    /** Stops the thread after answering what is already waiting, and saves. */
    @Override public void close() {
        closing = true;
        requests.offer(new Request<>(() -> null, new CompletableFuture<>())); // wakes the thread; if there is no room, it is awake
        boolean interrupted = false;
        while (owner.isAlive()) {
            try {
                owner.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    boolean isStopped() { return stopped; }

    private <T> CompletableFuture<T> ask(Work<T> work) {
        Request<T> r = new Request<>(work, new CompletableFuture<>());
        if (closing || stopped) {
            r.answer().completeExceptionally(new Refused("This account is closed"));
        } else if (!requests.offer(r)) {
            r.answer().completeExceptionally(new Refused("Too many requests are waiting. Try again in a moment"));
        } else if (stopped) {
            turnAwayWaiting(); // the thread stopped between the first check and the offer
        }
        return r.answer();
    }

    // ======================================================================================
    // The owner thread
    // ======================================================================================

    private void loop() {
        try {
            while (!closing) {
                Request<?> r = requests.poll(timeToNextJob(), TimeUnit.NANOSECONDS);
                for (int n = 0; r != null; r = ++n < 256 ? requests.poll() : null) answer(r);
                if (state == State.PLAYING) moveMarket();
                publishIfDue();
                saveIfDue();
            }
            for (Request<?> r; (r = requests.poll()) != null; ) answer(r);
            save();
            if (state == State.PLAYING) state = State.PAUSED;
        } catch (InterruptedException | RuntimeException | Error e) {
            fail(e);
        } finally {
            stopped = true;
            turnAwayWaiting();
            publish();
        }
    }

    private <T> void answer(Request<T> r) {
        try {
            T result = r.work().run();
            unpublished = unsaved = true;
            r.answer().complete(result);
        } catch (Refused e) {
            r.answer().completeExceptionally(e);
        } catch (SQLException e) {
            lostDatabase(e);
            r.answer().completeExceptionally(new Refused(problem));
        } catch (RuntimeException e) {
            r.answer().completeExceptionally(e);
            throw e; // the account may be half changed, so stop rather than trade on
        }
    }

    private void turnAwayWaiting() {
        for (Request<?> r; (r = requests.poll()) != null; ) r.answer().completeExceptionally(new Refused("This account is closed"));
    }

    private long timeToNextJob() {
        long now = System.nanoTime(), wait = 1_000_000_000L;
        if (unpublished) wait = Math.min(wait, lastPublish + PUBLISH_EVERY - now);
        if (unsaved && state != State.FINISHED) wait = Math.min(wait, lastSave + SAVE_EVERY - now);
        if (state == State.PLAYING) wait = Math.min(wait, 5_000_000L);
        return Math.max(0, wait);
    }

    // --- the market -----------------------------------------------------------------------

    private void anchor() {
        wallAnchor = System.nanoTime();
        marketAnchor = run.clock();
    }

    private void moveMarket() {
        long started = System.nanoTime();
        long target = marketAnchor + (long) ((started - wallAnchor) * speed);
        try {
            while (state == State.PLAYING) {
                OptionalLong next = run.nextEventTime();
                if (next.isPresent() && next.getAsLong() > target) break;
                stepOnce();
                if (System.nanoTime() - started > MARKET_SLICE) {
                    // This computer can't keep up with the speed asked for. Go as fast as it can, without a backlog.
                    if (target - run.clock() > TOO_FAR_BEHIND * speed) anchor();
                    break;
                }
            }
        } catch (SQLException e) {
            lostDatabase(e);
        }
    }

    private void stepOnce() throws SQLException {
        if (run.stepInstant() == 0) {
            run.finish();
            closingPositions.clear();
            state = State.FINISHED;
        } else {
            finishClosingPositions();
        }
        unpublished = unsaved = true;
    }

    private void finishClosingPositions() {
        for (Iterator<InstrumentSpec> it = closingPositions.iterator(); it.hasNext(); ) {
            InstrumentSpec instrument = it.next();
            TradingSession s = run.session(instrument);
            if (!s.workingOrders().isEmpty()) continue; // a cancel is still on its way
            it.remove();
            long qty = s.positionQty();
            if (qty == 0) continue;
            SimOrder order = SimOrder.market(run.nextOrderId(), run.accountId(), qty > 0 ? Side.SELL : Side.BUY, Math.abs(qty));
            if (!run.submit(instrument, order)) problem = "Couldn't close " + instrument.symbol() + ": " + order.statusReason();
        }
    }

    private void lostDatabase(SQLException e) {
        if (state == State.PLAYING) state = State.PAUSED;
        problem = "Can't reach the database, so the replay is paused. Check that it is running, then press Play. (" + e.getMessage() + ")";
        unpublished = true;
    }

    private void fail(Throwable e) {
        state = State.FAILED;
        problem = "This account stopped: " + e.getMessage() + ". Go back and open it again to carry on from the last save.";
        System.getLogger(LiveAccount.class.getName()).log(System.Logger.Level.ERROR, "account " + run.accountId() + " stopped", e);
    }

    // --- saving and showing ---------------------------------------------------------------

    private void saveIfDue() {
        if (unsaved && (state == State.FINISHED || System.nanoTime() - lastSave >= SAVE_EVERY)) save();
    }

    private void save() {
        if (!unsaved) return;
        boolean hadProblem = problem != null && problem.startsWith("Couldn't save");
        try {
            run.save();
            unsaved = false;
            if (hadProblem) {
                problem = null;
                unpublished = true;
            }
        } catch (SQLException e) {
            if (problem == null) problem = "Couldn't save; trying again every few seconds. (" + e.getMessage() + ")";
            unpublished = true;
        }
        lastSave = System.nanoTime();
    }

    private void publishIfDue() {
        if (unpublished && System.nanoTime() - lastPublish >= PUBLISH_EVERY) publish();
    }

    private void publish() {
        unpublished = false;
        lastPublish = System.nanoTime();
        latest = view();
        try {
            screen.accept(latest);
        } catch (RuntimeException e) {
            // Nobody watching is no reason to stop trading.
            System.getLogger(LiveAccount.class.getName()).log(System.Logger.Level.WARNING, "couldn't send an update", e);
        }
    }

    private AccountView view() {
        AccountSnapshot a = run.snapshot();
        List<AccountView.Instrument> instruments = new ArrayList<>();
        for (InstrumentSpec i : run.instruments()) instruments.add(view(i));
        List<AccountView.Order> orders = new ArrayList<>();
        Set<Long> shown = new HashSet<>();
        for (InstrumentSpec i : run.instruments()) {
            for (SimOrder o : run.session(i).workingOrders()) {
                orders.add(view(o, i));
                shown.add(o.id());
            }
        }
        for (SimulationRun.PlacedOrder p : run.recentOrders(ORDERS_SHOWN)) {
            if (shown.add(p.order().id())) orders.add(view(p.order(), p.instrument()));
        }
        aheadAtJoin.keySet().retainAll(shown);
        List<AccountView.Fill> fills = run.recentFills().stream().map(f -> new AccountView.Fill(f.fillId(), f.fill().tsNanos() / 1_000_000,
                f.instrument().symbol(), f.fill().side().name(), f.fill().qty(), f.fill().priceTicks(), f.realizedPnlCents())).toList();
        return new AccountView(++seq, run.accountId(), name, dataSet, practice, state, speed, run.clock() / 1_000_000,
                run.eventCursor(), eventCount, problem,
                new AccountView.Money(a.equityCents(), a.buyingPowerCents(), a.cashCents(), a.realizedPnlCents(), a.unrealizedPnlCents(),
                        a.feesCents(), a.marginUsedCents(), a.marginReservedCents(), a.maintenanceMarginCents(), a.dailyPnlCents(),
                        a.dailyLossLocked()),
                instruments, orders, fills);
    }

    private AccountView.Instrument view(InstrumentSpec i) {
        BookView book = run.book(i);
        List<AccountView.Trade> trades = run.recentTrades(i).stream().map(t -> new AccountView.Trade(t.tsNanos() / 1_000_000,
                t.aggressor() == null ? null : t.aggressor().name(), t.priceTicks(), t.qty())).toList();
        Mark mark = run.session(i).mark();
        BigDecimal tick = i.tickSize().stripTrailingZeros();
        return new AccountView.Instrument(i.symbol(), tick.toPlainString(), Math.max(2, tick.scale()), i.tickValueCents(),
                trades.isEmpty() ? null : trades.get(0).price(), levels(book, Side.BUY), levels(book, Side.SELL),
                run.session(i).positionQty(), averageEntry(run.openLots(i)),
                mark.ticks(), mark.basis(), closingPositions.contains(i), trades);
    }

    private static List<AccountView.Level> levels(BookView book, Side side) {
        List<AccountView.Level> out = new ArrayList<>(LEVELS);
        for (Iterator<PriceLevel> it = book.levelsFromBest(side); it.hasNext() && out.size() < LEVELS; ) {
            PriceLevel l = it.next();
            out.add(new AccountView.Level(l.priceTicks(), l.qty()));
        }
        return out;
    }

    private static Double averageEntry(List<PositionLot> lots) {
        long qty = 0;
        double sum = 0;
        for (PositionLot l : lots) {
            qty += l.qtyRemaining();
            sum += (double) l.entryPriceTicks() * l.qtyRemaining();
        }
        return qty == 0 ? null : sum / qty;
    }

    private AccountView.Order view(SimOrder o, InstrumentSpec i) {
        Long ahead = run.session(i).queueAheadQty(o.id()).orElse(null);
        if (ahead != null) aheadAtJoin.putIfAbsent(o.id(), ahead);
        return new AccountView.Order(o.id(), i.symbol(), o.side().name(), o.type().name(), o.qty(), o.filledQty(), o.limitPrice(),
                o.triggerPrice(), o.status().name(), o.statusReason(), !o.status().isTerminal(), o.cancelPending(), o.id() < 0,
                ahead, aheadAtJoin.get(o.id()));
    }

    // --- checks ---------------------------------------------------------------------------

    private InstrumentSpec instrument(String symbol) {
        return run.instruments().stream().filter(i -> i.symbol().equals(symbol)).findFirst()
                .orElseThrow(() -> new Refused("This account doesn't trade " + symbol));
    }

    private void requireTradable() {
        if (state == State.FINISHED) throw new Refused("The replay has finished. Start a new session to trade again");
        if (state == State.FAILED) throw new Refused(problem);
    }
}

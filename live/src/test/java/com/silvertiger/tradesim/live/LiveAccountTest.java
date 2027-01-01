package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.account.Mark;
import com.silvertiger.tradesim.live.AccountView.State;
import com.silvertiger.tradesim.live.LiveAccount.Outcome;
import com.silvertiger.tradesim.matching.OrderType;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.persistence.SimulationRun;
import com.silvertiger.tradesim.persistence.SimulationStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class LiveAccountTest {

    static final int THREADS = 32;

    TestSchema db;
    LiveSessions sessions;
    final List<AccountView> screen = new ArrayList<>();
    final Set<String> screenThreads = ConcurrentHashMap.newKeySet();

    @BeforeEach void open() throws Exception {
        db = new TestSchema();
        sessions = newSessions();
        sessions.prepare(2);
    }

    @AfterEach void close() throws Exception {
        db.dataSource.cut = false;
        sessions.close();
        db.close();
    }

    LiveSessions newSessions() {
        return new LiveSessions(db.dataSource, v -> {
            screenThreads.add(Thread.currentThread().getName());
            synchronized (screen) { screen.add(v); }
        });
    }

    static OrderRequest limit(Side side, long qty, long price) { return new OrderRequest("ES", side, OrderType.LIMIT, qty, price, null, null); }

    static OrderRequest market(Side side, long qty) { return new OrderRequest("ES", side, OrderType.MARKET, qty, null, null, null); }

    static void until(BooleanSupplier done) throws InterruptedException {
        while (!done.getAsBoolean()) Thread.sleep(5);
    }

    static String refusal(CompletableFuture<?> f) {
        CompletionException e = assertThrows(CompletionException.class, f::join);
        return assertThrows(Refused.class, () -> { throw e.getCause(); }).getMessage();
    }

    /** Runs the same job on many threads that all start together. */
    static <T> List<T> together(int threads, Callable<List<T>> job) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads), go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<List<T>>> all = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                all.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return job.call();
                }));
            }
            ready.await();
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<List<T>> f : all) out.addAll(f.get());
            return out;
        }
    }

    // ======================================================================================

    /** $100,000 backs four contracts at $25,000 each. 1,600 orders for one contract race for them. */
    @Test
    void ordersArrivingTogetherCantShareTheSameMargin() throws Exception {
        for (boolean playing : new boolean[] {false, true}) {
            LiveAccount a = sessions.start(LiveSessions.PRACTICE);
            if (playing) a.play(1).join();
            List<Outcome> outcomes = together(THREADS, () -> {
                List<CompletableFuture<Outcome>> mine = new ArrayList<>();
                for (int i = 0; i < 50; i++) mine.add(a.submit(limit(Side.BUY, 1, 23_000))); // far below the market, so none fill
                return mine.stream().map(CompletableFuture::join).toList();
            });
            AccountView v = a.pause().join();
            Set<Long> ids = new HashSet<>();
            for (Outcome o : outcomes) assertTrue(ids.add(o.orderId()), "every order has its own number");
            assertEquals(THREADS * 50, ids.size());
            assertEquals(4, outcomes.stream().filter(Outcome::accepted).count());
            assertTrue(outcomes.stream().filter(o -> !o.accepted()).allMatch(o -> o.reason().contains("buying power")));
            assertEquals(10_000_000, v.money().marginReserved());
            assertEquals(0, v.money().buyingPower());
        }
    }

    /** Everything at once, from every thread. Resuming then recalculates the account and compares it with what was saved. */
    @Test
    void aCrowdOfRandomTradersLeavesAConsistentAccount() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        a.play(50).join();
        SplittableRandom seeds = new SplittableRandom(5);
        List<String> results = together(8, () -> {
            SplittableRandom r;
            synchronized (seeds) { r = seeds.split(); }
            List<String> mine = new ArrayList<>();
            for (int i = 0; i < 250; i++) {
                AccountView.Instrument es = a.latest().instruments().get(r.nextInt(2));
                Side side = r.nextBoolean() ? Side.BUY : Side.SELL;
                long price = es.bids().get(0).price() + r.nextInt(9) - 4;
                CompletableFuture<?> f = switch (r.nextInt(12)) {
                    case 0, 1, 2, 3 -> a.submit(new OrderRequest(es.symbol(), side, OrderType.LIMIT, 1 + r.nextInt(2), price, null, null));
                    case 4 -> a.submit(new OrderRequest(es.symbol(), side, OrderType.MARKET, 1, null, null, null));
                    case 5 -> a.submit(new OrderRequest(es.symbol(), side, OrderType.STOP, 1, null, price, null));
                    case 6 -> a.submit(new OrderRequest(es.symbol(), side, OrderType.TRAILING_STOP, 1, null, null, 4L));
                    case 7, 8, 9 -> a.cancel(1 + r.nextInt(400));
                    case 10 -> r.nextInt(3) == 0 ? a.closePosition(es.symbol()) : r.nextInt(10) == 0 ? a.pause() : a.step();
                    default -> a.play(50);
                };
                try {
                    f.join();
                    mine.add("done");
                } catch (CompletionException e) {
                    mine.add(assertThrows(Refused.class, () -> { throw e.getCause(); }).getMessage());
                }
                Thread.sleep(r.nextInt(8));
            }
            return mine;
        });
        assertEquals(2_000, results.size(), "every request was answered");
        AccountView before = a.pause().join();
        long contracts = before.money().fees() / 225;
        System.out.printf("crowd: %,d of %,d market events, %d contracts traded%n", before.event(), before.eventCount(), contracts);
        assertTrue(contracts > 50 && before.state() == State.PAUSED, "enough happened to be worth checking");
        sessions.close();

        synchronized (screen) {
            for (int i = 1; i < screen.size(); i++) assertTrue(screen.get(i).seq() > screen.get(i - 1).seq());
        }
        assertEquals(Set.of("account-" + a.accountId()), screenThreads, "only the owner ever touched the account");

        sessions = newSessions();
        AccountView after = sessions.resume(a.accountId()).latest();
        assertEquals(before.money(), after.money());
        assertEquals(before.event(), after.event());
        assertEquals(before.fills(), after.fills());
        assertEquals(before.instruments().stream().map(i -> List.of(i.symbol(), i.position(), "" + i.averageEntry(), i.bids(), i.asks(), i.trades())).toList(),
                after.instruments().stream().map(i -> List.of(i.symbol(), i.position(), "" + i.averageEntry(), i.bids(), i.asks(), i.trades())).toList());
        assertEquals(before.orders().stream().map(o -> o.id() + o.status() + o.ahead()).toList(),
                after.orders().stream().map(o -> o.id() + o.status() + o.ahead()).toList());
    }

    @Test
    void replaysInRealTimeAndCanBePaused() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        long start = a.latest().clockMillis(), wall = System.nanoTime();
        a.play(10).join();
        Thread.sleep(1_000);
        AccountView v = a.pause().join();
        double market = v.clockMillis() - start, expected = (System.nanoTime() - wall) / 1e6 * 10;
        assertTrue(Math.abs(market - expected) < 2_500, "10x speed moved the market " + market + "ms, expected about " + expected);
        Thread.sleep(300);
        assertEquals(v.clockMillis(), a.latest().clockMillis(), "nothing moves while paused");
        AccountView stepped = a.step().join();
        assertTrue(stepped.event() > v.event() && stepped.state() == State.PAUSED);
    }

    @Test
    void closingAPositionWaitsForTheCancelsFirst() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        a.play(5).join();
        assertTrue(a.submit(market(Side.BUY, 2)).join().accepted());
        until(() -> a.latest().instruments().get(0).position() == 2);
        long last = a.latest().instruments().get(0).last();
        // Two exits at once. If the closing order went out before they were cancelled, the account could end up short.
        assertTrue(a.submit(limit(Side.SELL, 2, last + 40)).join().accepted());
        assertTrue(a.submit(new OrderRequest("ES", Side.SELL, OrderType.STOP, 2, null, last - 40, null)).join().accepted());
        until(() -> a.latest().orders().stream().filter(AccountView.Order::open).count() == 2);
        a.pause().join();
        assertTrue(a.closePosition("ES").join().accepted());
        assertTrue(refusal(a.submit(market(Side.BUY, 1))).contains("Wait until your ES position has closed"));
        a.play(5).join();
        until(() -> a.latest().instruments().get(0).position() == 0);
        AccountView v = a.pause().join();
        assertTrue(v.orders().stream().noneMatch(AccountView.Order::open));
        assertEquals(List.of("FILLED", "CANCELED", "CANCELED", "FILLED"), v.orders().stream().map(AccountView.Order::status).toList());
        assertTrue(a.submit(limit(Side.BUY, 1, last - 40)).join().accepted(), "and trading can go on");
    }

    @Test
    void mistakesAreExplainedAndChangeNothing() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        AccountView before = a.latest();
        assertTrue(refusal(a.submit(new OrderRequest("AAPL", Side.BUY, OrderType.MARKET, 1, null, null, null))).contains("doesn't trade AAPL"));
        assertTrue(refusal(a.submit(new OrderRequest("ES", Side.BUY, OrderType.LIMIT, 1, null, null, null))).contains("needs a limit price"));
        assertTrue(refusal(a.submit(new OrderRequest("ES", null, OrderType.MARKET, 1, null, null, null))).contains("buy or sell"));
        assertTrue(refusal(a.submit(new OrderRequest("ES", Side.BUY, OrderType.TRAILING_STOP, 1, null, null, 0L))).contains("at least one tick"));
        assertTrue(refusal(a.submit(limit(Side.BUY, 1, Long.MAX_VALUE))).contains("out of range"));
        assertTrue(refusal(a.submit(market(Side.BUY, 0))).contains("at least 1"));
        assertThrows(Refused.class, () -> a.play(0));
        assertThrows(Refused.class, () -> a.play(Double.NaN));
        assertFalse(a.cancel(99).join().accepted());
        Outcome tooBig = a.submit(market(Side.BUY, 11)).join();
        assertFalse(tooBig.accepted());
        assertEquals(1, tooBig.orderId(), "the mistakes above used no order numbers");
        assertEquals(before.money(), a.pause().join().money());
        assertTrue(a.submit(market(Side.BUY, 1)).join().accepted());
    }

    @Test
    void finishesSavesAndTakesNoMoreOrders() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        a.submit(market(Side.BUY, 1)).join();
        a.play(1_000).join();
        until(() -> a.latest().state() == State.FINISHED);
        assertEquals(a.latest().eventCount(), a.latest().event());
        assertTrue(refusal(a.submit(market(Side.SELL, 1))).contains("has finished"));
        assertTrue(refusal(a.play(1)).contains("has finished"));
        sessions.close();
        sessions = newSessions();
        assertTrue(sessions.accounts().get(0).finished());
        assertEquals(State.FINISHED, sessions.resume(a.accountId()).latest().state());
        LiveAccount next = sessions.start(LiveSessions.PRACTICE);
        assertEquals("practice-market 2", next.latest().name());
    }

    @Test
    void sessionsFromOlderRulesSayWhyTheyCantBeOpened() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        assertEquals(Mark.Basis.MID, a.latest().instruments().get(0).markBasis());
        sessions.close();
        db.sql("UPDATE account SET rules_version = 1");
        sessions = newSessions();
        assertEquals(1, sessions.accounts().size(), "still listed");
        assertTrue(assertThrows(Refused.class, () -> sessions.resume(a.accountId())).getMessage().contains("different margin rules"));
    }

    @Test
    void closingWhilePlayingSavesTheLastMoment() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        assertTrue(a.submit(market(Side.BUY, 1)).join().accepted());
        a.play(50).join();
        until(() -> a.latest().instruments().get(0).position() == 1);
        sessions.close();
        AccountView end = a.latest();
        assertTrue(refusal(a.submit(market(Side.SELL, 1))).contains("closed"));
        sessions = newSessions();
        AccountView back = sessions.resume(a.accountId()).latest();
        assertEquals(end.event(), back.event());
        assertEquals(end.money(), back.money());
        assertEquals(State.PAUSED, back.state());
    }

    @Test
    void losingTheDatabasePausesAndNothingIsForgotten() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        a.submit(market(Side.BUY, 1)).join();
        a.play(1_000).join();
        db.dataSource.cut = true;
        until(() -> a.latest().problem() != null && a.latest().problem().contains("the replay is paused"));
        assertEquals(State.PAUSED, a.latest().state());
        assertTrue(a.submit(limit(Side.SELL, 1, 25_000)).join().accepted(), "orders still work from memory");
        db.dataSource.cut = false;
        assertNull(a.play(1_000).join().problem());
        until(() -> a.latest().state() == State.FINISHED);
        sessions.close();
        sessions = newSessions();
        assertEquals(a.latest().money(), sessions.resume(a.accountId()).latest().money());
    }

    @Test
    void anAccountTakenOverElsewhereStopsInsteadOfOverwriting() throws Exception {
        LiveAccount a = sessions.start(LiveSessions.PRACTICE);
        a.pause().join();
        SimulationRun other = new SimulationStore(db.dataSource).resume(a.accountId());
        other.stepInstant();
        other.save();
        a.step().join();
        until(a::isStopped);
        until(() -> a.latest().state() == State.FAILED);
        assertTrue(a.latest().problem().contains("another program"), a.latest().problem());
        assertTrue(refusal(a.submit(market(Side.BUY, 1))).contains("closed"));
        assertEquals(other.eventCursor(), sessions.resume(a.accountId()).latest().event(), "opening it again carries on from the save");
    }
}

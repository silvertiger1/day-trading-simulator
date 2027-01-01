package com.silvertiger.tradesim.matching;

import com.silvertiger.tradesim.matching.market.PriceLevel;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.matching.market.RealOrderView;
import com.silvertiger.tradesim.matching.market.ReplayBook;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;

/**
 * Matches one session's (one instrument's) simulated orders against replayed real liquidity.
 *
 * <p><b>Single deterministic stream.</b> Callers merge user commands and real market events into one
 * non-decreasing timestamp order; anything earlier than the engine clock throws
 * {@link CausalityViolationException}. On a tie, the caller delivers market events first, so a user
 * command at ts T sees the book as of the end of T and nothing later.
 *
 * <p><b>Deferred actions.</b> Order arrivals and cancel arrivals (from the {@link LatencyModel}) and
 * triggered-stop executions are scheduled at a due time D. An action due at D runs after every
 * market event with ts &lt;= D, i.e. just before the first event with ts &gt; D, in scheduling order.
 *
 * <p><b>No market impact.</b> Simulated orders never alter the real book. Within one instant, liquidity
 * taken by simulated takers is remembered so two orders can't both consume the same real size; that
 * memory resets on the next real event.
 *
 * <p>Not thread-safe by design: one engine per session, driven by a single thread.
 */
public final class MatchingEngine {

    private final ReplayBook book;
    private final MatchingListener listener;
    private final LatencyModel latency;
    private final PriceLevelQueueTracker queues = new PriceLevelQueueTracker();
    private final StopOrderMonitor stops = new StopOrderMonitor();
    private final SelfTradePreventionPolicy stp = new SelfTradePreventionPolicy();

    private final Map<Long, SimOrder> liveOrders = new LinkedHashMap<>();
    private final Map<Long, Long> inFlightArrivalDue = new HashMap<>();
    private final Map<Long, Long> takenFromBids = new HashMap<>();
    private final Map<Long, Long> takenFromAsks = new HashMap<>();

    private enum ActionKind { ORDER_ARRIVES, CANCEL_ARRIVES, EXECUTE_TRIGGERED }

    private record Deferred(long dueTs, long seq, ActionKind kind, SimOrder order) {}

    private final PriorityQueue<Deferred> scheduled = new PriorityQueue<>(
            Comparator.comparingLong(Deferred::dueTs).thenComparingLong(Deferred::seq));
    private long nextActionSeq;

    private long clock = Long.MIN_VALUE;
    private Long lastTradePrice;

    public MatchingEngine(ReplayBook book, MatchingListener listener) {
        this(book, listener, LatencyModel.ZERO);
    }

    public MatchingEngine(ReplayBook book, MatchingListener listener, LatencyModel latency) {
        this.book = Objects.requireNonNull(book);
        this.listener = Objects.requireNonNull(listener);
        this.latency = Objects.requireNonNull(latency);
    }

    // ======================================================================================
    // User commands
    // ======================================================================================

    public void submit(SimOrder order, long ts) {
        advanceClock(ts);
        if (liveOrders.containsKey(order.id()) || order.status() != OrderStatus.PENDING || order.filledQty() > 0) {
            throw new IllegalStateException("Order " + order.id() + " already submitted");
        }
        order.markSubmitted(ts);
        liveOrders.put(order.id(), order);

        long delay = latency.entryDelayNanos(order);
        if (delay == 0) {
            arrive(order);
            return;
        }
        long due = Math.addExact(ts, delay);
        order.setStatus(OrderStatus.PENDING_NEW, "in flight, arrives at ts=" + due);
        inFlightArrivalDue.put(order.id(), due);
        schedule(due, ActionKind.ORDER_ARRIVES, order);
        listener.onOrderUpdated(order);
    }

    /**
     * Sends a cancel. Returns false if the order is unknown, already terminal, or already has a cancel
     * in flight. With latency, true means "sent": the outcome arrives later as CANCELED or via
     * {@link MatchingListener#onCancelRejected}, and the order can still fill in between.
     */
    public boolean cancel(long orderId, long ts) {
        advanceClock(ts);
        SimOrder o = liveOrders.get(orderId);
        if (o == null || o.status().isTerminal() || o.cancelPending()) return false;

        long delay = latency.cancelDelayNanos(o);
        Long orderArrival = inFlightArrivalDue.get(orderId);
        if (delay == 0 && orderArrival == null) {
            applyCancel(o);
            return true;
        }
        // Same session, same wire: a cancel can't overtake the order it cancels.
        long due = Math.addExact(ts, delay);
        if (orderArrival != null) due = Math.max(due, orderArrival);
        o.setCancelPending(true);
        schedule(due, ActionKind.CANCEL_ARRIVES, o);
        listener.onOrderUpdated(o);
        return true;
    }

    /** Moves the clock forward without an event, running every scheduled action due before {@code ts}. */
    public void advanceTo(long ts) {
        advanceClock(ts);
    }

    /** Records an order refused before it reached the exchange (margin or risk limits). It never becomes live. */
    public void reject(SimOrder order, long ts, String reason) {
        advanceClock(ts);
        if (liveOrders.containsKey(order.id()) || order.status() != OrderStatus.PENDING) {
            throw new IllegalStateException("Order " + order.id() + " already submitted");
        }
        order.markSubmitted(ts);
        order.setStatus(OrderStatus.REJECTED, reason);
        listener.onOrderUpdated(order);
    }

    /** Broker-side cancel: takes effect at once, with no latency, even on an order still in flight. */
    public boolean cancelImmediately(long orderId, long ts, String reason) {
        advanceClock(ts);
        SimOrder o = liveOrders.get(orderId);
        if (o == null) return false;
        stops.remove(orderId);
        finish(o, OrderStatus.CANCELED, reason);
        return true;
    }

    /** Runs every scheduled action regardless of due time. Call at end of replay. */
    public void drainScheduled() {
        while (!scheduled.isEmpty()) runNext();
    }

    // ======================================================================================
    // Real market events
    // ======================================================================================

    public void onMarketEvent(RealMarketEvent event) {
        advanceClock(event.tsNanos());
        takenFromBids.clear();
        takenFromAsks.clear();

        switch (event) {
            case RealMarketEvent.Add a -> {
                book.apply(a);
                fillOnCrossingArrival(a.side(), a.priceTicks(), a.qty());
            }
            case RealMarketEvent.Modify m -> {
                Optional<RealOrderView> prev = book.order(m.orderId());
                boolean losesPriority = prev.map(p -> p.priceTicks() != m.priceTicks() || m.qty() > p.qty()).orElse(true);
                queues.onRealModify(m.orderId(), m.qty(), losesPriority);
                book.apply(m);
                if (prev.isPresent() && prev.get().priceTicks() != m.priceTicks()) {
                    fillOnCrossingArrival(prev.get().side(), m.priceTicks(), m.qty());
                }
            }
            case RealMarketEvent.Delete d -> {
                queues.onRealDelete(d.orderId());
                book.apply(d);
            }
            case RealMarketEvent.Trade t -> {
                book.apply(t);
                lastTradePrice = t.priceTicks();
                fillRestingOnTrade(t);
                evaluateStops(t.priceTicks());
            }
            case RealMarketEvent.Clear c -> {
                book.apply(c);
                // Queue position is unknowable after a reset; expire rather than guess.
                for (PriceLevelQueueTracker.QueuePosition p : queues.positions()) {
                    finish(p.order, OrderStatus.EXPIRED, "book cleared; queue position lost");
                }
            }
        }
    }

    // ======================================================================================
    // Deferred actions
    // ======================================================================================

    private void schedule(long dueTs, ActionKind kind, SimOrder order) {
        scheduled.add(new Deferred(dueTs, nextActionSeq++, kind, order));
    }

    private void advanceClock(long ts) {
        if (ts < clock) throw new CausalityViolationException(ts, clock);
        while (!scheduled.isEmpty() && scheduled.peek().dueTs() < ts) runNext();
        clock = ts;
    }

    private void runNext() {
        Deferred d = scheduled.poll();
        clock = Math.max(clock, d.dueTs());
        takenFromBids.clear();   // a new instant: taker memory from the previous one no longer applies
        takenFromAsks.clear();
        SimOrder o = d.order();
        switch (d.kind()) {
            case ORDER_ARRIVES -> {
                inFlightArrivalDue.remove(o.id());
                if (!o.status().isTerminal()) arrive(o);
            }
            case CANCEL_ARRIVES -> {
                o.setCancelPending(false);
                if (o.status().isTerminal()) {
                    listener.onCancelRejected(o, "too late to cancel: order already " + o.status());
                } else {
                    applyCancel(o);
                }
            }
            case EXECUTE_TRIGGERED -> {
                if (!o.status().isTerminal()) execute(o);
            }
        }
    }

    private void arrive(SimOrder order) {
        order.markArrived(clock);
        if (order.type().isDormantUntilTriggered()) {
            order.setStatus(OrderStatus.PENDING, null);
            stops.add(order, lastTradePrice);
            listener.onOrderUpdated(order);
        } else {
            execute(order);
        }
    }

    private void applyCancel(SimOrder o) {
        stops.remove(o.id());
        finish(o, OrderStatus.CANCELED, "user cancel");
    }

    // ======================================================================================
    // Execution of incoming (taker) orders
    // ======================================================================================

    private record Slice(long priceTicks, long qty) {}

    private record Plan(List<Slice> slices, long total, boolean blockedBySelf) {}

    private void execute(SimOrder o) {
        Long limit = effectiveLimit(o);
        Plan plan = plan(o, limit);

        if (o.type() == OrderType.FOK && plan.total() < o.remaining()) {
            finish(o, OrderStatus.CANCELED, "FOK: full quantity not available");
            return;
        }
        for (Slice s : plan.slices()) {
            takenMap(o.side().opposite()).merge(s.priceTicks(), s.qty(), Long::sum);
            fill(o, s.priceTicks(), s.qty(), Liquidity.TAKER);
        }
        if (o.remaining() == 0) return;

        if (plan.blockedBySelf()) {
            finish(o, OrderStatus.CANCELED, "self-trade prevention (cancel newest)");
        } else if (o.type().restsRemainder()) {
            rest(o, limit);
        } else {
            finish(o, OrderStatus.CANCELED, switch (o.type()) {
                case IOC -> "IOC: unfilled remainder";
                case FOK -> "FOK: full quantity not available";
                default -> "insufficient liquidity";
            });
        }
    }

    private static Long effectiveLimit(SimOrder o) {
        return switch (o.type()) {
            case MARKET, STOP, TRAILING_STOP -> null;
            case LIMIT, IOC, FOK, STOP_LIMIT -> o.limitPrice();
        };
    }

    /** Walks real contra liquidity best-first, honouring the limit and self-trade prevention. Pure: no side effects. */
    private Plan plan(SimOrder o, Long limit) {
        Side side = o.side();
        Side contra = side.opposite();
        SelfTradePreventionPolicy.Block block = stp.findBlock(o, queues.positions());
        Map<Long, Long> taken = takenMap(contra);

        List<Slice> slices = new ArrayList<>();
        long need = o.remaining();
        long total = 0;
        boolean blocked = false;

        Iterator<PriceLevel> it = book.levelsFromBest(contra);
        while (need > 0 && it.hasNext()) {
            PriceLevel lvl = it.next();
            if (limit != null && !side.canTradeAt(limit, lvl.priceTicks())) break;

            long available = Math.max(0, lvl.qty() - taken.getOrDefault(lvl.priceTicks(), 0L));
            if (block != null) {
                int depth = side.compareDepth(lvl.priceTicks(), block.priceTicks());
                if (depth > 0) { blocked = true; break; }                          // own order sits in front of this level
                if (depth == 0) available = Math.min(available, block.aheadQty()); // only real size queued ahead of own order
            }
            long q = Math.min(need, available);
            if (q > 0) {
                slices.add(new Slice(lvl.priceTicks(), q));
                need -= q;
                total += q;
            }
            if (block != null && lvl.priceTicks() == block.priceTicks() && need > 0) { blocked = true; break; }
        }
        // Remainder would still reach the own order (e.g. no real level at its price).
        if (!blocked && need > 0 && block != null
                && (limit == null || side.canTradeAt(limit, block.priceTicks()))) {
            blocked = true;
        }
        return new Plan(slices, total, blocked);
    }

    private void rest(SimOrder o, long price) {
        queues.join(o, price, book);
        if (o.status() != OrderStatus.PARTIALLY_FILLED) o.setStatus(OrderStatus.WORKING, null);
        listener.onOrderUpdated(o);
    }

    // ======================================================================================
    // Passive fills of resting orders
    // ======================================================================================

    /**
     * Allocates one trade print across resting simulated orders in virtual FIFO: at each price level,
     * the print first consumes real size ahead, then earlier simulated orders, then later ones.
     * For a position p: leftover = tradeQty - realConsumedAhead(p) - filledToEarlierSimsAtLevel.
     */
    private void fillRestingOnTrade(RealMarketEvent.Trade t) {
        if (t.aggressor() == null) return; // unattributed print: can't know which side it hit, stay conservative
        Side passive = t.aggressor().opposite();
        Map<Long, Long> filledAtLevelThisPrint = new HashMap<>();

        for (PriceLevelQueueTracker.QueuePosition p : queues.positions()) { // rest order == restSeq order
            SimOrder o = p.order;
            if (o.side() != passive || o.status().isTerminal()) continue;

            if (t.priceTicks() == p.price) {
                long realConsumed = queues.consumeRealAhead(p, t.qty());
                long simConsumed = filledAtLevelThisPrint.getOrDefault(p.price, 0L);
                long leftover = t.qty() - realConsumed - simConsumed;
                if (leftover > 0) {
                    long q = Math.min(leftover, o.remaining());
                    filledAtLevelThisPrint.merge(p.price, q, Long::sum);
                    fill(o, p.price, q, Liquidity.MAKER);
                }
            } else if (passive.canTradeAt(p.price, t.priceTicks())) {
                // Traded through our price: every order at our level, simulated or real, was exhausted first.
                fill(o, p.price, o.remaining(), Liquidity.MAKER);
            }
        }
    }

    /**
     * A real order arrived at a price crossing resting simulated orders that have no real size ahead
     * (we'd be the best price in the book). It trades with them best price first, then rest order,
     * until its quantity runs out, which is how an exchange would sweep them.
     */
    private void fillOnCrossingArrival(Side realSide, long price, long qty) {
        long left = qty;
        for (PriceLevelQueueTracker.QueuePosition p : queues.positionsByPriority(realSide.opposite())) {
            if (left <= 0) break;
            SimOrder o = p.order;
            if (o.status().isTerminal()) continue;
            if (!o.side().canTradeAt(p.price, price)) break;  // sorted by priority: nothing further crosses
            if (p.realAheadQty() > 0) continue;               // real size ahead would have taken it (feed would show a trade)
            long q = Math.min(left, o.remaining());
            fill(o, p.price, q, Liquidity.MAKER);
            left -= q;
        }
    }

    // ======================================================================================
    // Stops
    // ======================================================================================

    private void evaluateStops(long tradePrice) {
        StopOrderMonitor.Result r = stops.onTrade(tradePrice);
        r.ratcheted().forEach(listener::onOrderUpdated);
        for (SimOrder o : r.triggered()) {
            o.setStatus(OrderStatus.TRIGGERED, "trigger " + o.triggerPrice() + " hit by print at " + tradePrice);
            listener.onOrderUpdated(o);
            // Stops are held exchange-side, so no entry latency applies after the trigger. Execution waits
            // until this packet's book deltas have landed, so the stop can't take liquidity the triggering
            // trade already consumed.
            schedule(clock, ActionKind.EXECUTE_TRIGGERED, o);
        }
    }

    // ======================================================================================
    // Plumbing
    // ======================================================================================

    private void fill(SimOrder o, long price, long qty, Liquidity liquidity) {
        int seq = o.applyFill(qty);
        listener.onFill(new SimFill(o.id(), o.accountId(), seq, o.side(), price, qty, clock, liquidity));
        if (o.remaining() == 0) {
            finish(o, OrderStatus.FILLED, null);
        } else {
            listener.onOrderUpdated(o);
        }
    }

    private void finish(SimOrder o, OrderStatus status, String reason) {
        o.setStatus(status, reason);
        queues.leave(o.id());
        liveOrders.remove(o.id());
        listener.onOrderUpdated(o);
    }

    private Map<Long, Long> takenMap(Side side) {
        return side == Side.BUY ? takenFromBids : takenFromAsks;
    }

    // ======================================================================================
    // Read side
    // ======================================================================================

    public Optional<SimOrder> liveOrder(long orderId) {
        return Optional.ofNullable(liveOrders.get(orderId));
    }

    /** Total qty ahead of a resting order (real + earlier simulated), for UI and {@code queue_ahead_qty}. */
    public Optional<Long> queueAheadQty(long orderId) {
        return queues.get(orderId).map(p -> queues.snapshot(p).total());
    }

    /** Breakdown of what is ahead: [real, simulated]. */
    public Optional<long[]> queueAheadBreakdown(long orderId) {
        return queues.get(orderId).map(p -> {
            PriceLevelQueueTracker.QueueSnapshot s = queues.snapshot(p);
            return new long[] {s.realAhead(), s.simAhead()};
        });
    }

    /** What an incoming order could still take from {@code side} at this instant, best price first. */
    public List<PriceLevel> takeable(Side side) {
        List<PriceLevel> out = new ArrayList<>();
        Map<Long, Long> taken = takenMap(side);
        for (Iterator<PriceLevel> it = book.levelsFromBest(side); it.hasNext(); ) {
            PriceLevel l = it.next();
            long left = l.qty() - taken.getOrDefault(l.priceTicks(), 0L);
            if (left > 0) out.add(new PriceLevel(l.priceTicks(), left));
        }
        return out;
    }

    public Long lastTradePrice() {
        return lastTradePrice;
    }

    public long clock() {
        return clock;
    }
}

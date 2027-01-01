package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.FillEngine;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.LatencyModel;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.MatchingListener;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimFill;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.matching.market.ReplayBook;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** One instrument traded by an account. Opened by {@link AccountService#openSession}. */
public final class TradingSession {

    private final AccountService account;
    private final InstrumentSpec instrument;
    private final MarginSpec margin;
    private final long feeCentsPerContract;
    private final MatchingEngine engine;
    private final Map<Long, SimOrder> working = new LinkedHashMap<>();
    private final ReplayBook book;
    private final MarkPrice markPrice;
    private long lastFillPrice;

    TradingSession(AccountService account, InstrumentSpec instrument, MarginSpec margin, MarkRules markRules,
                   long feeCentsPerContract, ReplayBook book, LatencyModel latency) {
        this.account = account;
        this.instrument = instrument;
        this.margin = margin;
        this.feeCentsPerContract = feeCentsPerContract;
        this.book = book;
        this.markPrice = new MarkPrice(markRules, book);
        MatchingListener orders = new MatchingListener() {
            @Override public void onFill(SimFill fill) { }

            @Override public void onOrderUpdated(SimOrder order) {
                if (order.status().isTerminal()) working.remove(order.id());
                account.listener().onOrderUpdated(order);
            }

            @Override public void onCancelRejected(SimOrder order, String reason) {
                account.listener().onCancelRejected(order, reason);
            }
        };
        // Liquidation orders come from the broker, so the trader's own connection latency doesn't apply to them.
        LatencyModel traderLatency = new LatencyModel() {
            @Override public long entryDelayNanos(SimOrder o) {
                return AccountService.isLiquidation(o.id()) ? 0 : latency.entryDelayNanos(o);
            }

            @Override public long cancelDelayNanos(SimOrder o) { return latency.cancelDelayNanos(o); }
        };
        this.engine = new MatchingEngine(book, new FillEngine(instrument, account.ledger(), this::onBooked, orders), traderLatency);
    }

    // --- What a trader or the replay calls ----------------------------------------------

    public void onMarketEvent(RealMarketEvent event) {
        account.advanceTo(event.tsNanos());
        engine.onMarketEvent(event);
    }

    /** Checks risk limits and margin, then sends the order. Returns false if refused; the reason is on the order. */
    public boolean submit(SimOrder order, long ts) {
        account.advanceTo(ts);
        return account.checkAndSend(this, order, ts);
    }

    /** See {@link MatchingEngine#cancel}. */
    public boolean cancel(long orderId, long ts) {
        account.advanceTo(ts);
        return engine.cancel(orderId, ts);
    }

    public InstrumentSpec instrument() { return instrument; }

    /** Signed contracts: positive long, negative short. */
    public long positionQty() { return account.ledger().position(account.id(), instrument).qty(); }

    /** The price this position is valued at now, for open P&L and margin. */
    public Mark mark() { return markPrice.at(account.clock(), positionQty(), lastFillPrice); }

    public List<SimOrder> workingOrders() { return List.copyOf(working.values()); }

    /** Size ahead of a resting order at its price, or empty if it isn't resting in the book. */
    public Optional<Long> queueAheadQty(long orderId) { return engine.queueAheadQty(orderId); }

    // --- What AccountService uses -------------------------------------------------------

    MatchingEngine engine() { return engine; }

    MarginSpec margin() { return margin; }

    long feeCentsPerContract() { return feeCentsPerContract; }

    void instantEnded(long ts) { markPrice.instantEnded(ts); }

    /** Whether anyone is there to close against. A position opened by buying is closed by selling to the bids. */
    boolean couldClose(Side openedBy) { return book.bestPrice(openedBy) != null; }

    void send(SimOrder order, long ts) {
        working.put(order.id(), order);
        engine.submit(order, ts);
    }

    void cancelAllImmediately(long ts, String reason) {
        for (SimOrder o : workingOrders()) engine.cancelImmediately(o.id(), ts, reason);
    }

    int openOrders() { return working.size(); }

    RiskLimitEnforcer.Exposure exposure() {
        long buys = 0, sells = 0;
        for (SimOrder o : working.values()) {
            if (o.side() == Side.BUY) buys = Math.addExact(buys, o.remaining());
            else sells = Math.addExact(sells, o.remaining());
        }
        return new RiskLimitEnforcer.Exposure(positionQty(), buys, sells);
    }

    long unrealizedPnlCents() {
        if (positionQty() == 0) return 0;
        return account.ledger().unrealizedPnlCentsAtHalfTicks(account.id(), instrument, mark().halfTicks());
    }

    private void onBooked(BookedFill booked) {
        lastFillPrice = booked.fill().priceTicks();
        account.onBooked(booked, Math.multiplyExact(feeCentsPerContract, booked.fill().qty()));
    }
}

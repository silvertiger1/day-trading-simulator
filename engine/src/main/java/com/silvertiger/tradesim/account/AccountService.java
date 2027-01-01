package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.account.Mark.Basis;
import com.silvertiger.tradesim.accounting.BookedFill;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.accounting.PositionLedger;
import com.silvertiger.tradesim.matching.CausalityViolationException;
import com.silvertiger.tradesim.matching.LatencyModel;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.SimOrder;
import com.silvertiger.tradesim.matching.market.PriceLevel;
import com.silvertiger.tradesim.matching.market.ReplayBook;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * One trading account: a single pool of cash and margin shared by every instrument it trades.
 *
 * <p><b>One clock.</b> All sessions share one replay clock, because margin compares positions at the same moment.
 * Events and orders across every session must arrive in time order; going backwards throws.
 *
 * <p><b>Margin calls.</b> When equity is below maintenance margin, just enough of the position with the largest unrealised
 * loss is closed at market to bring the account back above it with a small buffer, then the next position if that wasn't
 * enough. The check runs between instants, never in the middle of one, so a liquidation can't take liquidity that the
 * trade which caused it had already used.
 *
 * <p><b>Fair prices.</b> Open P&L uses each instrument's {@link Mark}. A position isn't closed while its price is being
 * held, since that is a sign the book is momentarily thin, or while there is nobody to close against.
 *
 * <p>Not thread-safe: one thread drives an account.
 */
public final class AccountService {

    private final long id;
    private final long startingCashCents;
    private final RiskLimitEnforcer risk;
    private final AccountListener listener;
    private final PositionLedger ledger = new PositionLedger();
    private final List<TradingSession> sessions = new ArrayList<>();
    private final Set<Long> usedOrderIds = new HashSet<>();

    private long clock = Long.MIN_VALUE;
    private long realizedCents;
    private long feesCents;
    private long dayStartEquityCents;
    private boolean dailyLossLocked;
    private long nextLiquidationId = -1;

    public AccountService(long id, long startingCashCents, RiskLimits limits, AccountListener listener) {
        if (startingCashCents <= 0) throw new IllegalArgumentException("starting cash must be positive");
        this.id = id;
        this.startingCashCents = startingCashCents;
        this.risk = new RiskLimitEnforcer(limits);
        this.listener = Objects.requireNonNull(listener);
        this.dayStartEquityCents = startingCashCents;
    }

    /** @param feeCentsPerContract commission plus exchange fees, charged per contract on every fill, both ways */
    public TradingSession openSession(InstrumentSpec instrument, MarginSpec margin, long feeCentsPerContract,
                                      ReplayBook book, LatencyModel latency) {
        return openSession(instrument, margin, MarkRules.defaultFor(instrument), feeCentsPerContract, book, latency);
    }

    public TradingSession openSession(InstrumentSpec instrument, MarginSpec margin, MarkRules markRules, long feeCentsPerContract,
                                      ReplayBook book, LatencyModel latency) {
        if (feeCentsPerContract < 0) throw new IllegalArgumentException("fee must be >= 0");
        for (TradingSession s : sessions) {
            if (s.instrument().id() == instrument.id()) {
                throw new IllegalStateException("account " + id + " already has a session for " + instrument.symbol());
            }
        }
        TradingSession session = new TradingSession(this, instrument, margin, markRules, feeCentsPerContract, book, latency);
        if (clock != Long.MIN_VALUE) session.engine().advanceTo(clock);
        sessions.add(session);
        return session;
    }

    /** Starts a new trading day: daily P&L restarts from current equity and a daily-loss lock is lifted. */
    public void startNewDay() {
        dayStartEquityCents = equityCents();
        dailyLossLocked = false;
    }

    /** End of replay: runs everything still scheduled, then a last margin check. */
    public void finish() {
        endInstant();
        for (TradingSession s : sessions) {
            s.engine().drainScheduled();
            clock = Math.max(clock, s.engine().clock());
        }
        for (TradingSession s : sessions) s.engine().advanceTo(clock);
        checkBetweenInstants();
    }

    public AccountSnapshot snapshot() {
        long used = 0, worst = 0, maintenance = 0, unrealized = 0;
        for (TradingSession s : sessions) {
            RiskLimitEnforcer.Exposure e = s.exposure();
            long qty = Math.abs(e.position());
            used = Math.addExact(used, Math.multiplyExact(qty, s.margin().initialCents()));
            worst = Math.addExact(worst, Math.multiplyExact(e.worstCase(), s.margin().initialCents()));
            maintenance = Math.addExact(maintenance, Math.multiplyExact(qty, s.margin().maintenanceCents()));
            unrealized = Math.addExact(unrealized, s.unrealizedPnlCents());
        }
        long cash = cashCents();
        return new AccountSnapshot(cash, realizedCents, feesCents, unrealized, used, worst - used, maintenance,
                cash + unrealized - dayStartEquityCents, dailyLossLocked);
    }

    public long id() { return id; }

    public PositionLedger ledger() { return ledger; }

    // ======================================================================================
    // Called by sessions
    // ======================================================================================

    long clock() { return clock; }

    static boolean isLiquidation(long orderId) { return orderId < 0; }

    AccountListener listener() { return listener; }

    /** Moves the whole account to {@code ts}. Every session's due actions run before anything at {@code ts} does. */
    void advanceTo(long ts) {
        if (ts < clock) throw new CausalityViolationException(ts, clock);
        if (ts == clock) return;
        endInstant();
        for (TradingSession s : sessions) s.engine().advanceTo(ts);
        clock = ts;
        checkBetweenInstants();
    }

    private void endInstant() {
        if (clock != Long.MIN_VALUE) for (TradingSession s : sessions) s.instantEnded(clock);
    }

    boolean checkAndSend(TradingSession session, SimOrder order, long ts) {
        if (order.accountId() != id) {
            throw new IllegalArgumentException("order " + order.id() + " belongs to account " + order.accountId() + ", not " + id);
        }
        if (order.id() <= 0) throw new IllegalArgumentException("order ids must be positive: " + order.id());
        if (!usedOrderIds.add(order.id())) throw new IllegalStateException("order id " + order.id() + " was already used");

        updateDailyLossLock();
        Optional<String> refusal = risk.check(order.side(), order.qty(), session.exposure(), openOrders(),
                session.margin(), snapshot(), unpriceable(session, order.side()));
        if (refusal.isPresent()) {
            session.engine().reject(order, ts, refusal.get());
            return false;
        }
        session.send(order, ts);
        return true;
    }

    /** Why new risk can't be taken on: somewhere there would be no price to value it at, or to get out at. */
    private Optional<String> unpriceable(TradingSession session, Side side) {
        for (TradingSession s : sessions) {
            if (s.positionQty() != 0 && s.mark().basis() == Basis.NO_PRICE) {
                return Optional.of("nobody is " + (s.positionQty() > 0 ? "bidding for " : "offering ") + s.instrument().symbol()
                        + ", so your position can't be valued: only orders that reduce risk are accepted");
            }
        }
        return session.couldClose(side) ? Optional.empty() : Optional.of("nobody is "
                + (side == Side.BUY ? "bidding for " : "offering ") + session.instrument().symbol() + ", so you couldn't get out again");
    }

    void onBooked(BookedFill booked, long feeCents) {
        realizedCents = Math.addExact(realizedCents, booked.realizedPnlCents());
        feesCents = Math.addExact(feesCents, feeCents);
        listener.onFill(booked, feeCents);
    }

    // ======================================================================================
    // Margin calls and daily loss
    // ======================================================================================

    private void checkBetweenInstants() {
        updateDailyLossLock();
        AccountSnapshot a = snapshot();
        if (a.equityCents() < a.maintenanceMarginCents()) {
            Set<TradingSession> tried = new HashSet<>(); // a thin book may not fill it all; try again next instant
            long shortfall;
            while ((shortfall = safeEquityCents() - equityCents()) > 0) {
                Optional<TradingSession> worst = sessions.stream()
                        .filter(s -> !tried.contains(s) && canLiquidate(s))
                        .min(Comparator.comparingLong(TradingSession::unrealizedPnlCents));
                if (worst.isEmpty()) break;
                tried.add(worst.get());
                liquidate(worst.get(), shortfall);
            }
        }
        updateDailyLossLock();
    }

    private static boolean canLiquidate(TradingSession s) {
        if (s.positionQty() == 0) return false;
        Basis basis = s.mark().basis();
        return (basis == Basis.MID || basis == Basis.CLOSING_PRICE)
                && !s.engine().takeable(MarkPrice.closingAgainst(s.positionQty())).isEmpty();
    }

    private void liquidate(TradingSession s, long shortfall) {
        AccountSnapshot a = snapshot();
        Mark mark = s.mark();
        long qty = s.positionQty(), close = contractsToClose(s, mark, shortfall);
        // Working orders go first: they could reopen the position, or block the liquidation as a self-trade.
        s.cancelAllImmediately(clock, "margin call");
        long orderId = nextLiquidationId--;
        listener.onMarginCall(new MarginCall(clock, s.instrument(), qty, close, mark, a.equityCents(), a.maintenanceMarginCents(), orderId));
        s.send(SimOrder.market(orderId, id, qty > 0 ? Side.SELL : Side.BUY, close), clock);
    }

    /**
     * The fewest contracts that make up the shortfall. Closing one frees its margin but costs a fee and the difference
     * between the mark and the price it really fills at, which gets worse further into the book. Contracts that would cost
     * more than they free are left for the next instant.
     */
    private static long contractsToClose(TradingSession s, Mark mark, long shortfallCents) {
        long position = s.positionQty(), left = Math.abs(position), close = 0;
        long freed = Math.subtractExact(s.margin().safeCents(), s.feeCentsPerContract());
        long shortfall = Math.multiplyExact(2, shortfallCents); // half cents, to match a mark in half ticks
        for (PriceLevel level : s.engine().takeable(MarkPrice.closingAgainst(position))) {
            long slip = Math.abs(2 * level.priceTicks() - mark.halfTicks()) * s.instrument().tickValueCents();
            long gain = 2 * freed - slip;
            if (gain <= 0 || left == 0 || shortfall <= 0) break;
            long take = Math.min(Math.min(left, level.qty()), Math.ceilDiv(shortfall, gain));
            close += take;
            left -= take;
            shortfall -= Math.multiplyExact(take, gain);
        }
        return close > 0 ? close : Math.abs(position); // no contract is worth closing alone, so there is no gentler way out
    }

    /** What a margin call aims for: maintenance margin and the buffer on everything still open. */
    private long safeEquityCents() {
        long sum = 0;
        for (TradingSession s : sessions) sum = Math.addExact(sum, Math.multiplyExact(Math.abs(s.positionQty()), s.margin().safeCents()));
        return sum;
    }

    private void updateDailyLossLock() {
        if (risk.breachesDailyLoss(equityCents() - dayStartEquityCents)) dailyLossLocked = true;
    }

    private int openOrders() {
        int n = 0;
        for (TradingSession s : sessions) n += s.openOrders();
        return n;
    }

    private long cashCents() { return startingCashCents + realizedCents - feesCents; }

    private long equityCents() {
        long sum = cashCents();
        for (TradingSession s : sessions) sum = Math.addExact(sum, s.unrealizedPnlCents());
        return sum;
    }
}

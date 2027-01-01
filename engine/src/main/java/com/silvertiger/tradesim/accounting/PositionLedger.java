package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.SimFill;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * FIFO tax-lot ledger for every (account, instrument) pair. Shared by all of an account's sessions.
 *
 * <p>A fill in the position's direction (or from flat) opens a lot. A fill against it closes open lots oldest
 * first, realising {@code (exit - entry) x qty x tick value x direction} on each. If it is larger than the whole
 * position, the remainder opens a lot the other way (a reversal).
 *
 * <p><b>All or nothing.</b> Each fill is validated and priced in full before any state changes, so a rejected
 * fill leaves the ledger exactly as it was.
 *
 * <p><b>Each fill counts once.</b> An order's fills must arrive as fillSeq 1, 2, 3... A repeat or a gap throws,
 * because either would silently corrupt P&L.
 *
 * <p>Not thread-safe, like the matching engine: one thread drives an account.
 */
public final class PositionLedger {

    private record Key(long accountId, long instrumentId) {}

    /** Mutable internal lot; callers only ever see {@link PositionLot} views. */
    private static final class Lot {
        final long id, qtyOpened, entryPriceTicks, entryTs, originatingFillId;
        long qtyRemaining;

        Lot(long id, long qty, long entryPriceTicks, long entryTs, long originatingFillId) {
            this.id = id;
            this.qtyOpened = qty;
            this.qtyRemaining = qty;
            this.entryPriceTicks = entryPriceTicks;
            this.entryTs = entryTs;
            this.originatingFillId = originatingFillId;
        }
    }

    private static final class Position {
        final InstrumentSpec instrument;
        /** Open lots, oldest first. Every open lot is on the same side. */
        final Deque<Lot> lots = new ArrayDeque<>();
        PositionSide side;            // meaningful only while lots is non-empty
        long openQty;
        long realizedPnlCents;
        long lastFillTs = Long.MIN_VALUE;

        Position(InstrumentSpec instrument) { this.instrument = instrument; }

        long signedQty() { return lots.isEmpty() ? 0 : side.sign() * openQty; }
    }

    private final Map<Key, Position> positions = new HashMap<>();
    private final Map<Long, Integer> lastFillSeqByOrder = new HashMap<>();
    private long nextFillId = 1;
    private long nextLotId = 1;
    private long nextConsumptionId = 1;

    // ======================================================================================
    // Write side
    // ======================================================================================

    public BookedFill book(InstrumentSpec instrument, SimFill fill) {
        Key key = new Key(fill.accountId(), instrument.id());
        Position existing = positions.get(key);
        validate(instrument, fill, existing);
        Position p = existing != null ? existing : new Position(instrument);

        // --- Plan: nothing below mutates until every number has been computed without overflow. ---
        PositionSide fillSide = PositionSide.openedBy(fill.side());
        boolean reduces = !p.lots.isEmpty() && p.side != fillSide;
        long toClose = reduces ? Math.min(fill.qty(), p.openQty) : 0;
        long toOpen = fill.qty() - toClose;
        long fillId = nextFillId;

        List<LotConsumption> consumptions = new ArrayList<>();
        long realized = 0;
        long left = toClose;
        for (Lot lot : p.lots) {
            if (left == 0) break;
            long q = Math.min(left, lot.qtyRemaining);
            long pnl = pnlCents(p.side, lot.entryPriceTicks, fill.priceTicks(), q, instrument);
            consumptions.add(new LotConsumption(nextConsumptionId + consumptions.size(), fillId, lot.id, q,
                    lot.entryPriceTicks, fill.priceTicks(), pnl));
            realized = Math.addExact(realized, pnl);
            left -= q;
        }
        long newRealized = Math.addExact(p.realizedPnlCents, realized);
        long newOpenQty = Math.addExact(p.openQty - toClose, toOpen);

        // --- Commit ---
        for (LotConsumption c : consumptions) {
            Lot oldest = p.lots.peekFirst();
            oldest.qtyRemaining -= c.qtyConsumed();
            if (oldest.qtyRemaining == 0) p.lots.removeFirst();
        }
        PositionLot opened = null;
        if (toOpen > 0) {
            p.side = fillSide;
            Lot lot = new Lot(nextLotId++, toOpen, fill.priceTicks(), fill.tsNanos(), fillId);
            p.lots.addLast(lot);
            opened = view(key, p, lot);
        }
        p.openQty = newOpenQty;
        p.realizedPnlCents = newRealized;
        p.lastFillTs = fill.tsNanos();
        positions.put(key, p);
        lastFillSeqByOrder.put(fill.orderId(), fill.fillSeq());
        nextFillId++;
        nextConsumptionId += consumptions.size();

        return new BookedFill(fillId, instrument, fill, consumptions, opened, rollup(key, p));
    }

    private void validate(InstrumentSpec instrument, SimFill fill, Position existing) {
        if (fill.qty() <= 0) throw new IllegalArgumentException("fill qty must be positive: " + fill);
        int expected = lastFillSeqByOrder.getOrDefault(fill.orderId(), 0) + 1;
        if (fill.fillSeq() != expected) {
            throw new IllegalStateException("order " + fill.orderId() + ": expected fillSeq " + expected
                    + " but got " + fill.fillSeq() + (fill.fillSeq() < expected ? " (already booked)" : " (a fill is missing)"));
        }
        if (existing == null) return;
        if (!existing.instrument.equals(instrument)) {
            throw new IllegalArgumentException("instrument " + instrument.id() + " is already booked with different terms: "
                    + existing.instrument + " vs " + instrument);
        }
        if (fill.tsNanos() < existing.lastFillTs) {
            throw new IllegalStateException("fill at ts=" + fill.tsNanos() + " is earlier than the last one booked (ts="
                    + existing.lastFillTs + "); FIFO needs fills in time order");
        }
    }

    // ======================================================================================
    // Read side
    // ======================================================================================

    public PortfolioPosition position(long accountId, InstrumentSpec instrument) {
        Key key = new Key(accountId, instrument.id());
        Position p = positions.get(key);
        return p == null ? new PortfolioPosition(accountId, instrument.id(), 0, 0) : rollup(key, p);
    }

    /** Open lots, oldest (next to be closed) first. */
    public List<PositionLot> openLots(long accountId, InstrumentSpec instrument) {
        Key key = new Key(accountId, instrument.id());
        Position p = positions.get(key);
        return p == null ? List.of() : p.lots.stream().map(l -> view(key, p, l)).toList();
    }

    /** What closing every open lot at {@code markTicks} would realise. */
    public long unrealizedPnlCents(long accountId, InstrumentSpec instrument, long markTicks) {
        Position p = positions.get(new Key(accountId, instrument.id()));
        if (p == null) return 0;
        long sum = 0;
        for (Lot l : p.lots) {
            sum = Math.addExact(sum, pnlCents(p.side, l.entryPriceTicks, markTicks, l.qtyRemaining, instrument));
        }
        return sum;
    }

    /**
     * The same at a price given in half ticks. On a contract whose half tick isn't a whole number of cents (6E), an odd
     * half cent is rounded down, against the trader.
     */
    public long unrealizedPnlCentsAtHalfTicks(long accountId, InstrumentSpec instrument, long markHalfTicks) {
        Position p = positions.get(new Key(accountId, instrument.id()));
        if (p == null) return 0;
        long sum = 0; // in half ticks x contracts
        for (Lot l : p.lots) {
            long move = Math.subtractExact(markHalfTicks, Math.multiplyExact(2, l.entryPriceTicks));
            sum = Math.addExact(sum, Math.multiplyExact(p.side == PositionSide.LONG ? move : -move, l.qtyRemaining));
        }
        return Math.floorDiv(Math.multiplyExact(sum, instrument.tickValueCents()), 2);
    }

    /** Quantity-weighted entry price of the open lots, for display only. Empty when flat. */
    public Optional<BigDecimal> averageEntryPrice(long accountId, InstrumentSpec instrument) {
        Position p = positions.get(new Key(accountId, instrument.id()));
        if (p == null || p.lots.isEmpty()) return Optional.empty();
        BigDecimal notionalTicks = BigDecimal.ZERO;
        for (Lot l : p.lots) {
            notionalTicks = notionalTicks.add(BigDecimal.valueOf(l.entryPriceTicks).multiply(BigDecimal.valueOf(l.qtyRemaining)));
        }
        return Optional.of(notionalTicks.multiply(instrument.tickSize())
                .divide(BigDecimal.valueOf(p.openQty), instrument.tickSize().scale() + 4, RoundingMode.HALF_EVEN));
    }

    // ======================================================================================
    // Plumbing
    // ======================================================================================

    private static long pnlCents(PositionSide side, long entryTicks, long exitTicks, long qty, InstrumentSpec instrument) {
        long ticks = Math.multiplyExact(side.sign(), Math.subtractExact(exitTicks, entryTicks));
        return Math.multiplyExact(Math.multiplyExact(ticks, qty), instrument.tickValueCents());
    }

    private static PortfolioPosition rollup(Key key, Position p) {
        return new PortfolioPosition(key.accountId(), key.instrumentId(), p.signedQty(), p.realizedPnlCents);
    }

    private static PositionLot view(Key key, Position p, Lot l) {
        return new PositionLot(l.id, key.accountId(), key.instrumentId(), p.side, l.qtyOpened, l.qtyRemaining,
                l.entryPriceTicks, l.entryTs, l.originatingFillId);
    }
}

package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.account.Mark.Basis;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.BookView;

/**
 * Works out a fair price for one instrument from its order book rather than from its last trade, so that one odd trade
 * can't cause a margin call.
 *
 * <p>The middle of the market is used while the spread is normal. When it isn't, the last good middle price stands in,
 * but only for a few seconds: in a real crash the spread stays wide, and a frozen price would hide the crash. After that
 * it is the price the position could actually be closed at. The time limit was Ziya Emre Bulutlar's suggestion.
 *
 * <p>All times are market time, so a replay gives the same answer at any speed.
 */
final class MarkPrice {

    private final MarkRules rules;
    private final BookView book;
    private Long lastGood;      // half ticks
    private Long doubtfulSince; // null while the spread is normal
    private Long lastBid, lastAsk; // the latest seen since the spread was last normal

    MarkPrice(MarkRules rules, BookView book) {
        this.rules = rules;
        this.book = book;
    }

    /** Call once an instant is over, and only then: in the middle of one the book is half updated. */
    void instantEnded(long ts) {
        Long mid = trustedMid();
        if (mid != null) {
            lastGood = mid;
            doubtfulSince = lastBid = lastAsk = null;
            return;
        }
        if (doubtfulSince == null) doubtfulSince = ts;
        Long bid = book.bestPrice(Side.BUY), ask = book.bestPrice(Side.SELL);
        if (bid != null) lastBid = bid;
        if (ask != null) lastAsk = ask;
    }

    /**
     * Changes nothing, so it can be asked at any time.
     *
     * @param position signed contracts, which decide whether the bid or the offer would close it
     * @param lastFill used only if there has never been a better price
     */
    Mark at(long now, long position, long lastFill) {
        Long mid = trustedMid();
        if (mid != null) return new Mark(mid, Basis.MID);
        long best = lastGood != null ? lastGood : 2 * lastFill;
        if (position == 0) return new Mark(best, Basis.HELD);
        boolean holding = lastGood != null && (doubtfulSince == null || now - doubtfulSince < rules.holdNanos());
        Long closing = book.bestPrice(closingAgainst(position));
        if (closing == null) {
            // If the price fell before the bids ran out, going back to the last good one would hide the fall.
            Long latest = position > 0 ? lastBid : lastAsk;
            return new Mark(holding || latest == null ? best : 2 * latest, Basis.NO_PRICE);
        }
        return holding ? new Mark(best, Basis.HELD) : new Mark(2 * closing, Basis.CLOSING_PRICE);
    }

    /** The side of the book a position closes against: a long sells to the bids. */
    static Side closingAgainst(long position) { return position > 0 ? Side.BUY : Side.SELL; }

    private Long trustedMid() {
        Long bid = book.bestPrice(Side.BUY), ask = book.bestPrice(Side.SELL);
        if (bid == null || ask == null) return null;
        long spread = ask - bid;
        return spread >= 1 && spread <= rules.maxSpreadTicks() ? bid + ask : null;
    }
}

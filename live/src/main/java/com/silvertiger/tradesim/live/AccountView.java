package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.account.Mark;

import java.util.List;

/**
 * Everything the screen shows about one account at one moment. Immutable, so it can leave the account's thread.
 * Prices are whole ticks, money is whole cents, and times are milliseconds since 1970 UTC.
 *
 * @param seq     goes up by one each time, so a late arrival can be recognised and ignored
 * @param problem something the trader should know, or null
 */
public record AccountView(
        long seq, long accountId, String name, String dataSet, boolean practice,
        State state, double speed, long clockMillis, long event, long eventCount, String problem,
        Money money, List<Instrument> instruments, List<Order> orders, List<Fill> fills) {

    public enum State { PLAYING, PAUSED, FINISHED, FAILED }

    public record Money(long equity, long buyingPower, long cash, long realized, long unrealized, long fees,
                        long marginUsed, long marginReserved, long maintenance, long today, boolean lossLocked) { }

    /**
     * @param averageEntry in ticks, or null when flat
     * @param mark         what the position is valued at, in ticks. Can fall halfway between two
     * @param markBasis    where that price came from
     */
    public record Instrument(String symbol, String tickSize, int decimals, long tickValue, Long last,
                             List<Level> bids, List<Level> asks, long position, Double averageEntry,
                             double mark, Mark.Basis markBasis,
                             boolean closing, List<Trade> trades) { }

    public record Level(long price, long qty) { }

    /** @param side who traded aggressively, or null if the feed didn't say */
    public record Trade(long millis, String side, long price, long qty) { }

    /**
     * @param ahead       contracts ahead in the queue, or null if the order isn't resting in the book
     * @param aheadAtJoin the same when it joined the queue
     */
    public record Order(long id, String symbol, String side, String type, long qty, long filled, Long limit, Long trigger,
                        String status, String reason, boolean open, boolean cancelling, boolean broker,
                        Long ahead, Long aheadAtJoin) { }

    public record Fill(long id, long millis, String symbol, String side, long qty, long price, long realized) { }
}

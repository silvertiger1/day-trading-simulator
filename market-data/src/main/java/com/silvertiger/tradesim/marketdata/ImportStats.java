package com.silvertiger.tradesim.marketdata;

/** What a {@link DatabentoMboReader} found in its file. */
public final class ImportStats {
    long records, marketEvents, trades, tradesWithoutSide, anomalies, gapWarnings, snapshotOrders, snapshotDifferences, droppedAtEnd;
    long firstTs, lastTs;

    /** Lines read, not counting the header. */
    public long records() { return records; }
    /** Groups of records that describe one thing happening at the exchange. */
    public long marketEvents() { return marketEvents; }
    public long trades() { return trades; }
    /** Mostly spread trades that imply a price here. They never fill a resting simulated order. */
    public long tradesWithoutSide() { return tradesWithoutSide; }
    /** Records that contradict the book so far, such as cancelling an unknown order. Skipped or repaired. */
    public long anomalies() { return anomalies; }
    /** Records Databento flagged because packets were lost. */
    public long gapWarnings() { return gapWarnings; }
    /** Orders already waiting in the book when the file starts. */
    public long snapshotOrders() { return snapshotOrders; }
    /** Corrections made by later midnight snapshots. Normally 0. */
    public long snapshotDifferences() { return snapshotDifferences; }
    /** Records of an unfinished event at the end of the file, left out. */
    public long droppedAtEnd() { return droppedAtEnd; }
    public long firstTs() { return firstTs; }
    public long lastTs() { return lastTs; }
}

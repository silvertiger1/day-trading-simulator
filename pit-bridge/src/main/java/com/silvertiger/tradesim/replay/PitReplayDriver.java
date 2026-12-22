package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.LookaheadViolationException;
import com.quantrse.orderbook.Message;
import com.quantrse.orderbook.OrderBookAggregator;
import com.quantrse.orderbook.SequenceGapHandler;
import com.silvertiger.tradesim.matching.MatchingEngine;
import com.silvertiger.tradesim.matching.market.BookView;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;

import java.util.Objects;

/**
 * Wires the existing pit-order-book pipeline into the matching engine:
 *
 * <pre>
 * raw Message ─▶ SequenceGapHandler ─▶ PIT horizon check ─┬─▶ PitMessageAdapter ─▶ MatchingEngine (owns L3Book)
 *                                                          └─▶ OrderBookAggregator (optional: L2/OBI features)
 * </pre>
 *
 * Two guarantees, kept separate on purpose:
 * <ul>
 *   <li><b>Horizon</b> (existing guardrail): nothing later than {@code horizonNs} may be applied.
 *       Throws {@link LookaheadViolationException}, same as {@code OrderBookAggregator.applyMessage(msg, max)}.</li>
 *   <li><b>Ordering</b> (engine): timestamps never go backwards. Throws {@code CausalityViolationException}.</li>
 * </ul>
 */
public final class PitReplayDriver {

    private final SequenceGapHandler gapHandler;
    private final PitMessageAdapter adapter;
    private final BookView engineBook;       // the same L3Book instance the engine drives
    private final MatchingEngine engine;
    private final OrderBookAggregator features; // nullable
    private long horizonNs = Long.MAX_VALUE;

    public PitReplayDriver(SequenceGapHandler gapHandler, PitMessageAdapter adapter, BookView engineBook,
                           MatchingEngine engine, OrderBookAggregator features) {
        this.gapHandler = Objects.requireNonNull(gapHandler);
        this.adapter = Objects.requireNonNull(adapter);
        this.engineBook = Objects.requireNonNull(engineBook);
        this.engine = Objects.requireNonNull(engine);
        this.features = features;
    }

    /** Advance the replay's point-in-time boundary (e.g. as the replay clock ticks). */
    public void setHorizon(long horizonNs) {
        if (horizonNs < this.horizonNs && this.horizonNs != Long.MAX_VALUE) {
            throw new IllegalArgumentException("horizon cannot move backwards");
        }
        this.horizonNs = horizonNs;
    }

    /** Feed one raw (possibly out-of-order) message from disk / Kafka. */
    public void onRawMessage(Message raw) {
        for (Message m : gapHandler.onMessage(raw)) apply(m);
    }

    /** End of stream: flush the gap buffer, then any scheduled engine actions. */
    public void finish() {
        for (Message m : gapHandler.drain()) apply(m);
        engine.drainScheduled();
    }

    private void apply(Message m) {
        if (m.timestampNs() > horizonNs) {
            throw new LookaheadViolationException("Message at t=" + m.timestampNs()
                    + " exceeds permitted point-in-time boundary t=" + horizonNs + " (orderId=" + m.orderId() + ")");
        }
        for (RealMarketEvent e : adapter.translate(m, engineBook)) engine.onMarketEvent(e);
        if (features != null) features.applyMessage(m, horizonNs);
    }
}

package com.silvertiger.tradesim.matching.market;

/**
 * A book the engine can drive. If the existing PIT replay engine already owns a book,
 * implement this as an adapter over it rather than using {@link L3Book}.
 */
public interface ReplayBook extends BookView {
    void apply(RealMarketEvent event);
}

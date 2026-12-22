package com.silvertiger.tradesim.accounting;

import java.util.List;

/**
 * The five Phase 1 contracts, with outright tick sizes and multipliers from CME Group's contract specifications
 * (checked December 2026). EUR/USD trades as the 6E future. Slice 4 moves these into the {@code instrument} table.
 */
public final class CmeInstruments {
    public static final InstrumentSpec ES = InstrumentSpec.of(1, "ES", "0.25", "50");          // $12.50 a tick
    public static final InstrumentSpec NQ = InstrumentSpec.of(2, "NQ", "0.25", "20");          // $5.00
    public static final InstrumentSpec CL = InstrumentSpec.of(3, "CL", "0.01", "1000");        // $10.00
    public static final InstrumentSpec GC = InstrumentSpec.of(4, "GC", "0.10", "100");         // $10.00
    public static final InstrumentSpec EUR_USD = InstrumentSpec.of(5, "6E", "0.00005", "125000"); // $6.25

    public static final List<InstrumentSpec> ALL = List.of(ES, NQ, CL, GC, EUR_USD);

    private CmeInstruments() { }
}

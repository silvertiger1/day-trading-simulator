package com.silvertiger.tradesim.accounting;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InstrumentSpecTest {

    @Test
    void tickValuesMatchTheExchangeSpecifications() {
        assertEquals(1250, CmeInstruments.ES.tickValueCents());
        assertEquals(500, CmeInstruments.NQ.tickValueCents());
        assertEquals(1000, CmeInstruments.CL.tickValueCents());
        assertEquals(1000, CmeInstruments.GC.tickValueCents());
        assertEquals(625, CmeInstruments.EUR_USD.tickValueCents());
    }

    @Test
    void pricesConvertExactly() {
        assertEquals(new BigDecimal("6000.25"), CmeInstruments.ES.toPrice(24_001));
        assertEquals(new BigDecimal("1.10005"), CmeInstruments.EUR_USD.toPrice(22_001));
    }

    @Test
    void contractWhoseTickIsNotAWholeCentIsRejectedRatherThanRounded() {
        assertThrows(IllegalArgumentException.class, () -> InstrumentSpec.of(9, "ZN", "0.015625", "1000")); // $15.625
        assertThrows(IllegalArgumentException.class, () -> InstrumentSpec.of(9, "BAD", "0", "50"));
        assertThrows(IllegalArgumentException.class, () -> InstrumentSpec.of(9, "BAD", "0.25", "-50"));
    }
}

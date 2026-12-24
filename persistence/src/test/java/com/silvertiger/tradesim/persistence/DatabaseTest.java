package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.silvertiger.tradesim.accounting.CmeInstruments.ES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DatabaseTest {

    @Test
    void migratingTwiceIsHarmlessAndEditedMigrationsAreRefused() throws SQLException {
        try (TestDatabase db = new TestDatabase()) {
            Database.migrate(db.dataSource);
            assertEquals(1, db.count("SELECT count(*) FROM schema_migration"));
            db.sql("UPDATE schema_migration SET checksum = 'something else'");
            assertThrows(IllegalStateException.class, () -> Database.migrate(db.dataSource));
        }
    }

    @Test
    void marketDataComesBackExactlyAsItWentIn() throws SQLException {
        try (TestDatabase db = new TestDatabase()) {
            SimulationStore store = new SimulationStore(db.dataSource);
            List<MarketEvent> events = RandomTrading.market(2_000, 3); // includes all five kinds, and unattributed trades
            long id = store.importMarketData("m", events);
            Map<Long, InstrumentSpec> instruments = new HashMap<>();
            RandomTrading.INSTRUMENTS.forEach(i -> instruments.put(i.id(), i));
            assertEquals(events, store.readEvents(id, 0, Integer.MAX_VALUE, instruments));
        }
    }

    @Test
    void badMarketDataIsRefusedWhole() throws SQLException {
        try (TestDatabase db = new TestDatabase()) {
            SimulationStore store = new SimulationStore(db.dataSource);
            assertThrows(IllegalArgumentException.class, () -> store.importMarketData("backwards", List.of(
                    new MarketEvent(ES, new RealMarketEvent.Trade(5, Side.BUY, 1, 1)),
                    new MarketEvent(ES, new RealMarketEvent.Trade(4, Side.BUY, 1, 1)))));
            assertEquals(0, db.count("SELECT count(*) FROM market_data_set"));
            store.importMarketData("ok", List.of(new MarketEvent(ES, new RealMarketEvent.Clear(1))));
            InstrumentSpec otherTerms = InstrumentSpec.of(ES.id(), "ES", "0.25", "5");
            assertThrows(IllegalArgumentException.class, () -> store.importMarketData("terms",
                    List.of(new MarketEvent(otherTerms, new RealMarketEvent.Clear(1)))));
        }
    }
}

package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.Message;
import com.quantrse.orderbook.MessageType;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.L3Book;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PitMessageAdapterTest {

    final L3Book book = new L3Book();
    final PitMessageAdapter adapter = new PitMessageAdapter(new PriceScale(0.01), PitMessageAdapter.SystemMessagePolicy.IGNORE);
    long seq;

    List<RealMarketEvent> feed(MessageType type, long id, char side, double price, long qty) {
        Message m = new Message(seq++, 1_000 + seq, type, id, side, price, qty);
        List<RealMarketEvent> out = adapter.translate(m, book);
        out.forEach(book::apply);
        return out;
    }

    @Test
    void addBecomesAddInTicks() {
        List<RealMarketEvent> out = feed(MessageType.ADD, 7, 'B', 150.25, 300);
        RealMarketEvent.Add a = assertInstanceOf(RealMarketEvent.Add.class, out.get(0));
        assertEquals(15025, a.priceTicks());
        assertEquals(Side.BUY, a.side());
        assertEquals(300, a.qty());
    }

    @Test
    void partialCancelKeepsPriorityViaSizeDownModify() {
        feed(MessageType.ADD, 7, 'B', 150.25, 300);
        RealMarketEvent.Modify m = assertInstanceOf(RealMarketEvent.Modify.class,
                feed(MessageType.CANCEL, 7, 'B', 150.25, 100).get(0));
        assertEquals(200, m.qty());
        assertEquals(15025, m.priceTicks());
    }

    @Test
    void fullCancelBecomesDelete() {
        feed(MessageType.ADD, 7, 'A', 150.30, 300);
        assertInstanceOf(RealMarketEvent.Delete.class, feed(MessageType.CANCEL, 7, 'A', 150.30, 300).get(0));
        assertTrue(book.order(7).isEmpty());
    }

    @Test
    void executeEmitsTradeFirstWithInferredAggressor() {
        feed(MessageType.ADD, 7, 'B', 150.25, 300);
        List<RealMarketEvent> out = feed(MessageType.EXECUTE, 7, 'B', 150.25, 120);
        RealMarketEvent.Trade t = assertInstanceOf(RealMarketEvent.Trade.class, out.get(0));
        assertEquals(Side.SELL, t.aggressor()); // a resting bid was hit by a seller
        assertEquals(120, t.qty());
        assertInstanceOf(RealMarketEvent.Modify.class, out.get(1));
    }

    @Test
    void anomaliesAreCountedNotApplied() {
        feed(MessageType.CANCEL, 99, 'B', 150.25, 10);   // unknown id
        feed(MessageType.ADD, 7, 'B', 150.25, 300);
        feed(MessageType.ADD, 7, 'B', 150.25, 300);       // duplicate id
        feed(MessageType.EXECUTE, 7, 'B', 150.20, 500);   // wrong price, oversized
        AdapterStats s = adapter.stats();
        assertEquals(1, s.unknownOrderIds());
        assertEquals(1, s.duplicateAdds());
        assertEquals(1, s.priceMismatches());
        assertEquals(1, s.oversizedReductions());
        assertTrue(book.order(7).isEmpty());              // clamped to the order's real size
    }

    @Test
    void offTickPriceIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> feed(MessageType.ADD, 7, 'B', 150.255, 300));
    }

    @Test
    void systemMessagePolicyIsExplicit() {
        PitMessageAdapter clearing = new PitMessageAdapter(new PriceScale(0.01), PitMessageAdapter.SystemMessagePolicy.CLEAR_BOOK);
        Message sys = new Message(0, 5, MessageType.SYSTEM, 0, 'B', 0.0, 0);
        assertInstanceOf(RealMarketEvent.Clear.class, clearing.translate(sys, book).get(0));
        assertEquals(0, adapter.translate(sys, book).size());
    }
}

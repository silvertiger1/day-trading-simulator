package com.silvertiger.tradesim.replay;

import com.quantrse.orderbook.Message;
import com.silvertiger.tradesim.matching.Side;
import com.silvertiger.tradesim.matching.market.BookView;
import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.matching.market.RealOrderView;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Translates one legacy {@link Message} (ADD / CANCEL / EXECUTE / SYSTEM, quantity as a delta) into
 * the engine's order-level {@link RealMarketEvent}s.
 *
 * <p>Must be called with the book in its state <i>before</i> the message is applied, because
 * CANCEL/EXECUTE carry a size delta and the adapter needs the order's current size and price.
 *
 * <p>EXECUTE becomes [Trade, Modify|Delete], trade first, which satisfies the engine's adapter contract.
 * The aggressor is inferred as the side opposite the executed resting order.
 */
public final class PitMessageAdapter {

    public enum SystemMessagePolicy { IGNORE, CLEAR_BOOK }

    private final PriceScale scale;
    private final SystemMessagePolicy systemPolicy;
    private final AdapterStats stats = new AdapterStats();

    public PitMessageAdapter(PriceScale scale, SystemMessagePolicy systemPolicy) {
        this.scale = Objects.requireNonNull(scale);
        this.systemPolicy = Objects.requireNonNull(systemPolicy);
    }

    public AdapterStats stats() {
        return stats;
    }

    public List<RealMarketEvent> translate(Message m, BookView book) {
        return switch (m.type()) {
            case ADD -> add(m, book);
            case CANCEL -> reduce(m, book, false);
            case EXECUTE -> reduce(m, book, true);
            case SYSTEM -> system(m);
        };
    }

    private List<RealMarketEvent> add(Message m, BookView book) {
        Side side = side(m.side());
        if (side == null) return List.of();
        if (book.order(m.orderId()).isPresent()) {
            stats.duplicateAdds++;
            return List.of();
        }
        stats.translated++;
        return List.of(new RealMarketEvent.Add(m.timestampNs(), m.orderId(), side, scale.toTicks(m.price()), m.quantity()));
    }

    private List<RealMarketEvent> reduce(Message m, BookView book, boolean executed) {
        Optional<RealOrderView> prev = book.order(m.orderId());
        if (prev.isEmpty()) {
            stats.unknownOrderIds++;
            return List.of();
        }
        RealOrderView o = prev.get();
        if (scale.toTicks(m.price()) != o.priceTicks()) stats.priceMismatches++; // the book's price is authoritative
        long delta = m.quantity();
        if (delta > o.qty()) {
            stats.oversizedReductions++;
            delta = o.qty();
        }
        stats.translated++;
        long remaining = o.qty() - delta;
        RealMarketEvent bookDelta = remaining == 0
                ? new RealMarketEvent.Delete(m.timestampNs(), o.orderId())
                : new RealMarketEvent.Modify(m.timestampNs(), o.orderId(), o.priceTicks(), remaining);
        if (!executed) return List.of(bookDelta);
        RealMarketEvent trade = new RealMarketEvent.Trade(m.timestampNs(), o.side().opposite(), o.priceTicks(), delta);
        return List.of(trade, bookDelta);
    }

    private List<RealMarketEvent> system(Message m) {
        stats.systemMessages++;
        return systemPolicy == SystemMessagePolicy.CLEAR_BOOK
                ? List.of(new RealMarketEvent.Clear(m.timestampNs()))
                : List.of();
    }

    private Side side(char c) {
        return switch (c) {
            case 'B' -> Side.BUY;
            case 'A' -> Side.SELL;
            default -> {
                stats.unknownSides++;
                yield null;
            }
        };
    }
}

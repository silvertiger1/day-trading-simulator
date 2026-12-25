package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.matching.market.RealMarketEvent;
import com.silvertiger.tradesim.persistence.MarketEvent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/** Several instruments' files as one stream in time order. Can be read once. Market events are never interleaved. */
public final class MergedMarketData implements Iterable<MarketEvent> {

    private record Head(DatabentoMboReader reader, int index, DatabentoMboReader.Group group) { }

    private final List<DatabentoMboReader> readers;
    private boolean used;

    public MergedMarketData(List<DatabentoMboReader> readers) { this.readers = List.copyOf(readers); }

    @Override public Iterator<MarketEvent> iterator() {
        if (used) throw new IllegalStateException("already read");
        used = true;
        PriorityQueue<Head> heads = new PriorityQueue<>(
                Comparator.comparingLong((Head h) -> h.group().ts()).thenComparingInt(Head::index));
        for (int i = 0; i < readers.size(); i++) push(heads, readers.get(i), i);
        return new Iterator<>() {
            private final Deque<MarketEvent> ready = new ArrayDeque<>();

            @Override public boolean hasNext() {
                if (ready.isEmpty() && !heads.isEmpty()) {
                    Head h = heads.poll();
                    for (RealMarketEvent e : h.group().events()) ready.add(new MarketEvent(h.reader().instrument(), e));
                    push(heads, h.reader(), h.index());
                }
                return !ready.isEmpty();
            }

            @Override public MarketEvent next() {
                if (!hasNext()) throw new NoSuchElementException();
                return ready.poll();
            }
        };
    }

    private static void push(PriorityQueue<Head> heads, DatabentoMboReader reader, int index) {
        try {
            DatabentoMboReader.Group g = reader.next();
            if (g != null) heads.add(new Head(reader, index, g));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

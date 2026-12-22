package com.silvertiger.tradesim.accounting;

import com.silvertiger.tradesim.matching.Side;

public enum PositionSide {
    LONG(1), SHORT(-1);

    private final int sign;

    PositionSide(int sign) { this.sign = sign; }

    /** +1 for long, -1 for short: the direction sign in every P&L formula. */
    public int sign() { return sign; }

    /** The position a fill on this order side opens. */
    static PositionSide openedBy(Side side) {
        return side == Side.BUY ? LONG : SHORT;
    }
}

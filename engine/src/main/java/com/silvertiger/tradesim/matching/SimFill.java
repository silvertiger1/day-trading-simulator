package com.silvertiger.tradesim.matching;

/** One execution against a simulated order. Maps 1:1 onto a {@code simulated_fill} row. */
public record SimFill(
        long orderId,
        long accountId,
        int fillSeq,
        Side side,
        long priceTicks,
        long qty,
        long tsNanos,
        Liquidity liquidity) {
}

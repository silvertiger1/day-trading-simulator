package com.silvertiger.tradesim.matching.market;

import com.silvertiger.tradesim.matching.Side;

public record RealOrderView(long orderId, Side side, long priceTicks, long qty) {}

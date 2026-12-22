package com.silvertiger.tradesim.account;

/** Per-account pre-trade limits. Maps onto {@code risk_limit}. Position size is per instrument. */
public record RiskLimits(long maxOrderSize, long maxPositionSize, int maxOpenOrders, long dailyLossLimitCents) {

    public static final RiskLimits NONE = new RiskLimits(Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE, Long.MAX_VALUE);

    public RiskLimits {
        if (maxOrderSize <= 0 || maxPositionSize <= 0 || maxOpenOrders <= 0 || dailyLossLimitCents <= 0) {
            throw new IllegalArgumentException("limits must be positive");
        }
    }
}

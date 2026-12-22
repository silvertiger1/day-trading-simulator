package com.silvertiger.tradesim.account;

/**
 * An account's money at one instant, in cents.
 *
 * @param cashCents              starting cash + realised P&L - fees
 * @param realizedPnlCents       trading P&L before fees
 * @param feesCents              commissions and exchange fees paid so far
 * @param unrealizedPnlCents     open positions at the last traded price
 * @param marginUsedCents        initial margin held by open positions
 * @param marginReservedCents    extra initial margin held in case working orders fill
 * @param maintenanceMarginCents equity below this triggers a margin call
 * @param dailyPnlCents          change in equity since the trading day began, after fees
 * @param dailyLossLocked        the daily loss limit was hit; only orders that reduce risk are accepted
 */
public record AccountSnapshot(
        long cashCents,
        long realizedPnlCents,
        long feesCents,
        long unrealizedPnlCents,
        long marginUsedCents,
        long marginReservedCents,
        long maintenanceMarginCents,
        long dailyPnlCents,
        boolean dailyLossLocked) {

    public long equityCents() { return cashCents + unrealizedPnlCents; }

    /** What is left to back new risk. Can be negative after losses. */
    public long buyingPowerCents() { return equityCents() - marginUsedCents - marginReservedCents; }
}

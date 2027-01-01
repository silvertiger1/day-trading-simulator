package com.silvertiger.tradesim.account;

import com.silvertiger.tradesim.matching.Side;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Pre-trade checks. Pure: decides from the numbers it is given and changes nothing.
 *
 * <p>Risk is measured as the worst case for an instrument: the largest position, long or short, that its working
 * orders could produce. A stop-loss and a take-profit on the same position therefore cost no extra margin, and an
 * order that cannot make the worst case any worse always passes the margin, position and daily-loss checks. A trader
 * in trouble must always be able to get out.
 */
final class RiskLimitEnforcer {

    /** One instrument's signed position and the quantity still working on each side. */
    record Exposure(long position, long workingBuys, long workingSells) {
        long worstCase() {
            return Math.max(Math.abs(position),
                    Math.max(Math.abs(position + workingBuys), Math.abs(position - workingSells)));
        }

        Exposure plus(Side side, long qty) {
            return side == Side.BUY
                    ? new Exposure(position, Math.addExact(workingBuys, qty), workingSells)
                    : new Exposure(position, workingBuys, Math.addExact(workingSells, qty));
        }
    }

    private final RiskLimits limits;

    RiskLimitEnforcer(RiskLimits limits) { this.limits = limits; }

    /**
     * Returns why the order must be refused, or empty if it may go.
     *
     * @param unpriceable why the account can't take on new risk at the moment, if it can't
     */
    Optional<String> check(Side side, long qty, Exposure now, int openOrders, MarginSpec margin, AccountSnapshot account,
                           Optional<String> unpriceable) {
        if (qty > limits.maxOrderSize()) {
            return Optional.of("order size " + qty + " exceeds the limit of " + limits.maxOrderSize());
        }
        if (openOrders >= limits.maxOpenOrders()) {
            return Optional.of("already at the limit of " + limits.maxOpenOrders() + " open orders");
        }
        long before = now.worstCase();
        long after = now.plus(side, qty).worstCase();
        if (after <= before) return Optional.empty();

        if (unpriceable.isPresent()) return unpriceable;
        if (account.dailyLossLocked()) {
            return Optional.of("daily loss limit reached: only orders that reduce risk are accepted");
        }
        if (after > limits.maxPositionSize()) {
            return Optional.of("position could reach " + after + ", over the limit of " + limits.maxPositionSize());
        }
        long extra = Math.multiplyExact(after - before, margin.initialCents());
        if (extra > account.buyingPowerCents()) {
            return Optional.of("insufficient buying power: needs " + dollars(extra) + ", has " + dollars(account.buyingPowerCents()));
        }
        return Optional.empty();
    }

    private static String dollars(long cents) {
        return "$" + BigDecimal.valueOf(cents, 2).toPlainString();
    }

    boolean breachesDailyLoss(long dailyPnlCents) {
        return dailyPnlCents <= -limits.dailyLossLimitCents();
    }
}

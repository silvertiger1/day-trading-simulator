package com.silvertiger.tradesim.persistence;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.InstrumentSpec;

import java.util.List;

/** Everything needed to open an account. None of it changes afterwards. */
public record AccountSetup(String name, long startingCashCents, RiskLimits limits, List<Session> sessions) {

    public record Session(InstrumentSpec instrument, MarginSpec margin, MarkRules markRules, long feeCentsPerContract,
                          LatencySettings latency) {
        public Session(InstrumentSpec instrument, MarginSpec margin, long feeCentsPerContract, LatencySettings latency) {
            this(instrument, margin, MarkRules.defaultFor(instrument), feeCentsPerContract, latency);
        }
    }

    public AccountSetup {
        sessions = List.copyOf(sessions);
        if (sessions.isEmpty()) throw new IllegalArgumentException("an account needs at least one instrument");
    }
}

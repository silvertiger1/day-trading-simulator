# Day Trading Simulator

A futures trading simulator in Java that replays an order-by-order market feed and fills your orders the way an
exchange queue would: you wait behind the orders that were there first, you get partial fills, and your stops slip.

**Status: in development.** The matching engine, the FIFO profit-and-loss ledger, margin and risk limits, saving to
PostgreSQL, and importing order-by-order CME data from Databento work and are tested. The tests use synthetic data; the importer has also been checked on real ES data. There
is no user interface yet. See the [roadmap](#roadmap).

## What works today

**Matching engine** (`engine`, package `matching`)

- Seven order types: market, limit, stop, stop-limit, IOC, FOK and trailing stop.
- Real queue position. When your limit order rests, the engine records exactly which orders are ahead of it, and fills
  you only once they have traded or cancelled.
- Order-entry and cancel latency, fixed or jittered from a seed. A cancel can arrive too late.
- Self-trade prevention: the newer order is cancelled.
- No lookahead. Orders and market events run in one time-ordered stream, and going backwards throws.
- Deterministic: the same input and seed give the same fills.

**Accounting** (`engine`, package `accounting`)

- FIFO tax lots. Every opening fill creates a lot; closing fills consume the oldest lots first.
- A full audit trail: each closing fill records which lots it closed and the profit or loss on each.
- Reversals: selling 5 when long 2 closes the 2 and opens a short of 3.
- Exact arithmetic. Prices are whole ticks and money is whole cents, so there is no floating-point rounding.
- All or nothing: a rejected fill (repeated, missing, out of order) leaves the ledger unchanged.
- ES, NQ, CL, GC and 6E (EUR/USD) contract terms are built in.

**Accounts and risk** (`engine`, package `account`)

- One pool of cash and margin shared by every instrument, on one replay clock.
- Orders are refused before they are sent if they break a limit: buying power, order size, position size, number of open
  orders, or daily loss.
- Orders that can't increase your risk pass the margin, position and daily-loss checks, so you can always get out.
- Margin calls: when equity falls below maintenance margin, the largest losing position is closed at market, then the
  next, until the account is safe.
- Commissions and fees are charged per contract and reported separately from trading P&L.

**Saving and resuming** (`persistence`, optional, needs PostgreSQL)

- Stop the program and pick up later exactly where you left off, including your place in every queue.
- Each save is one transaction, so a crash loses only the work since the last save and never leaves half of one.
- Orders, fills, tax lots, margin calls and account balances are ordinary tables you can query with SQL.
- Resuming replays the saved inputs and compares the outcome with the saved results. If history was edited, or the
  engine's rules changed, it refuses to continue.
- Two programs can't overwrite each other's saves.

**Real market data** (`market-data`, optional, needs PostgreSQL)

- Imports Databento's CME order-by-order (`mbo`) files for ES, NQ, CL, GC and 6E, and merges several into one timeline.
- Checks the price before downloading, and won't go over a limit you set.
- Treats the several records of one market event as a single moment, so you can never trade on a half-updated book.
- Refuses files that would give wrong queue positions, and says why. Reports lost packets and contradictory records.
- A replay command that waits in the real queue and shows how long each fill took.

**Bridge** (`pit-bridge`, optional) connects the engine to my
[pit-order-book](https://github.com/silvertiger1/pit-order-book) project, which reconstructs order books from raw ticks.

## Try it

Needs JDK 21+ and Maven 3.9+.

```bash
mvn test
java -cp engine/target/classes com.silvertiger.tradesim.demo.FifoDemo
```

`FifoDemo` is a short scripted ES session with invented prices:

```
Fill #1  BUY  2 ES @ 6000.00
    opened lot 1     LONG 2 @ 6000.00
Fill #2  BUY  3 ES @ 6002.00
    opened lot 2     LONG 3 @ 6002.00
Fill #3  SELL 6 ES @ 6000.75
    closed 2 of lot 1   6000.00 -> 6000.75   +$75.00
    closed 3 of lot 2   6002.00 -> 6000.75   -$187.50
    opened lot 3     SHORT 1 @ 6000.75

Position -1 ES, realised -$112.50, unrealised +$25.00 at 6000.25
```

Fill #3 is a stop at 6001.00. The trade that triggered it also took the last 6001.00 bid, so it filled one tick lower.

`MarginCallDemo` (same command, different class name) trades ES and CL from one account until it gets a margin call.
Prices, margins and fees are invented:

```
Filled   BUY  2 ES @ 6000.00   trading P&L $0.00
Filled   BUY  2 CL @ 70.00   trading P&L $0.00
  equity $4,991.00   buying power $991.00   maintenance $3,200.00   fees $9.00
REJECTED BUY 2   insufficient buying power: needs $2000.00, has $991.00
  equity $2,491.00   buying power -$1,509.00   maintenance $3,200.00   fees $9.00
MARGIN CALL   equity $2,491.00 is below $3,200.00: closing +2 ES
Filled   SELL 2 ES @ 5974.75   trading P&L -$2,525.00
  equity $2,461.50   buying power $461.50   maintenance $1,600.00   fees $13.50
```

### With the database

Needs Docker. This starts PostgreSQL on port 5433, runs the database tests, then runs a demo twice:

```bash
docker compose up -d --wait
mvn -Pdatabase package
java -jar persistence/target/persistence-0.5.0-SNAPSHOT.jar
java -jar persistence/target/persistence-0.5.0-SNAPSHOT.jar
```

The second run is a new program that finds the account and carries on:

```
Second run: account found in the database and resumed
  market events replayed 3   cash $4,995.50   fees $4.50   realised P&L $0.00
  holding LONG 2 ES from 6000.00
  working SELL 2 ES at 6002.00, 18 contracts ahead in the queue
Replaying the rest of the market...
  market events replayed 5   cash $5,191.00   fees $9.00   realised P&L $200.00
  flat, no working orders
```

`docker compose down` stops the database and keeps the data; `docker compose down -v` deletes it. To use a different
database, set `TRADESIM_DB_URL`, `TRADESIM_DB_USER` and `TRADESIM_DB_PASSWORD`.

### With real market data

Needs the database running and a [Databento](https://databento.com) account. Downloads cost money or credit, so check first.
In Git Bash or any Unix shell, this asks for your API key without showing it, and forgets it when you close the window:

```bash
read -rsp "Databento key: " DATABENTO_API_KEY && export DATABENTO_API_KEY
alias mdt='java -jar market-data/target/market-data-0.5.0-SNAPSHOT.jar'
mdt cost ES 2026-12-15T00:00 2026-12-15T00:10
mdt download ES 2026-12-15T00:00 2026-12-15T00:10 --max-cost 1.00
mdt import es-dec-15 ES=data/ES-2026-12-15.csv
mdt replay es-dec-15 ES
```

Downloads start at 00:00 UTC on a weekday because that is when Databento supplies the full order book. The data is
licensed, so `.gitignore` keeps it out of this repository. Don't republish it.

### With the order book bridge

Install pit-order-book first (run `mvn install` in its folder), then:

```bash
mvn -Ppit-bridge test
```

## How it is tested

105 JUnit tests: 72 in `engine`, 12 in `pit-bridge`, 10 in `persistence`, 11 in `market-data`. The ones that carry the most weight:

- **P&L reconciliation.** 100,000 random fills across the five contracts. After every fill, the ledger must agree with
  two calculations that share none of its logic: a cash-flow total, and a slow queue that matches one contract at a time.
- **Account reconciliation.** 200 random accounts trade all five contracts, with 81 margin calls. After every step, equity
  must match raw money in and out, and no position may stay under-margined past the moment it happens.
- **Full replay.** 200,000 synthetic order-book messages with a random trader using all seven order types under
  latency. It produces 4,250 fills and 785 reversals, reconciled after each fill, and a second run must match exactly.
- **Crash and resume.** An account is saved, abandoned mid-trade and resumed 30 times. All 7,874 rows it leaves behind must
  be identical to those of an account that was never interrupted.
- **Importer against an exchange.** A simulated exchange trades and writes files in Databento's format. After each of 39,046
  events, every order must be at the right price, size and place in its queue.
- **Order-book parity.** The engine's book and pit-order-book's must show the same top 10 levels after every message.

## Design

```
your orders ───> margin and risk checks ─┐
                                         ├─ one time-ordered stream ─> MatchingEngine ─> FillEngine ─> PositionLedger
market events ───────────────────────────┘                             (one per instrument)            (one per account)
                                                                                                             │
                 AccountService: cash, margin, fees, margin calls <──────────────────────────────────────────┘
```

- **No market impact.** Your orders never change the replayed book, so history stays as it happened. Large orders
  therefore look easier to fill than they would be in reality.
- **FIFO rather than average cost**, because an average hides which entry a profit or loss came from.
- **The position is derived** from open lots. It is never a separate number that could drift.
- **Margin uses the worst case**: the largest position your working orders could create. A stop-loss and a take-profit on
  the same position cost nothing extra.
- **Losses count straight away.** Buying power is based on equity, including open profit and loss, not cash alone.
- **Inputs are the record; results are checked against them.** The market events and your orders are enough to rebuild
  everything else. Restoring a snapshot instead would lose queue positions and orders in flight.
- **Time is when you could have known.** Imported events use the time they were received, not the earlier time the exchange
  processed them.
- **Margin figures are inputs.** Brokers and exchanges change them often, so none are built in.

## Roadmap

- [x] 1. Matching engine, queue position, latency, order-book bridge
- [x] 2. FIFO lots, audit trail, realised and unrealised P&L
- [x] 3. Accounts: buying power, margin, risk limits, margin-call liquidation
- [x] 4. PostgreSQL persistence: save, resume and audit
- [x] 5. Import and replay of CME data from Databento
- [ ] 6. Spring Boot service with live updates over WebSockets
- [ ] Later: browser interface, news summaries, a trading glossary and tutor chatbot

## About

Built by Andrew Mene-Otubu ([silvertiger1](https://github.com/silvertiger1)). I make the design decisions; the code is
written with AI assistance (Claude). For learning and simulation only. It places no real orders and is not financial advice.

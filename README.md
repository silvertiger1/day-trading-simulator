# Day Trading Simulator

A futures trading simulator in Java that replays an order-by-order market feed and fills your orders the way an
exchange queue would: you wait behind the orders that were there first, you get partial fills, and your stops slip.

**Status: in development.** You can trade a practice market, or CME data you have imported from Databento, on a screen in
your browser. The tests use synthetic data; the importer has also been checked on real ES data. See the [roadmap](#roadmap).

![The trading screen: an order book, two orders waiting in their queues, and the account](docs/trading-screen.png)

*The practice market. All prices are invented.*

## What works today

**Trading screen** (`live`, needs PostgreSQL)

- Order book, position, profit and loss, and all seven order types, updated up to 10 times a second.
- Each working order shows its place in the queue: how many contracts are ahead, and how many were when it joined.
- Play, pause, step one event at a time, or replay at up to 100 times real speed. Close it and carry on later.
- One thread owns each account, and orders, cancels, market data and saves all go through it in turn. Orders that arrive
  at the same moment can't both spend the same margin.
- A practice market with invented prices is built in, so no market data is needed to try it.
- Only your own computer can connect, and other websites open in your browser can't send it orders.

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
- A fair price for open positions, so one odd trade can't cause a margin call and a real crash still does:

  | Order book | Price used for open P&L and margin |
  |---|---|
  | Normal spread | Halfway between best bid and best offer |
  | Spread too wide, first 3 seconds | The last normal price |
  | Still too wide after that | Best bid if you're long, best offer if you're short |
  | Nobody to close against | The last known price, and orders that add risk are refused |

- Partial margin calls: when equity falls below maintenance margin, only as many contracts are closed as it takes to get
  back above it with a small buffer. The largest losing position goes first.
- Commissions and fees are charged per contract and reported separately from trading P&L.

**Saving and resuming** (`persistence`, optional, needs PostgreSQL)

- Stop the program and pick up later exactly where you left off, including your place in every queue.
- Each save is one transaction, so a crash loses only the work since the last save and never leaves half of one.
- Orders, fills, tax lots, margin calls and account balances are ordinary tables you can query with SQL.
- Resuming replays the saved inputs and compares the outcome, margin included, with the saved results. If history was edited, or the
  engine's rules changed, it refuses to continue.
- Two programs can't overwrite each other's saves.

**Real market data** (`market-data`, optional, needs PostgreSQL)

- Imports Databento's CME order-by-order (`mbo`) files for ES, NQ, CL, GC and 6E, and merges several into one timeline.
- Checks the price before downloading, and won't go over a limit you set.
- Treats the several records of one market event as a single moment, so you can never trade on a half-updated book.
- Refuses files that would give wrong queue positions, and says why. Reports lost packets and contradictory records.
- Names the exact contract, and warns if trading is about to move to the next one.
- A `spreads` command that shows how wide the market gets, for how long, and how the margin rules would treat it.
- A replay command that joins the real queue every five seconds and times how long fills take.

**Bridge** (`pit-bridge`, optional) connects the engine to my
[pit-order-book](https://github.com/silvertiger1/pit-order-book) project, which reconstructs order books from raw ticks.

## Try it

### The trading screen

Needs JDK 21+, Maven 3.9+ and Docker. The first build downloads Spring Boot, so it takes a few minutes.

```bash
docker compose up -d --wait
mvn -Pdatabase package
java -jar live/target/live-0.7.0-SNAPSHOT.jar
```

When it says `Started LiveApplication`, open http://localhost:8080 and choose **Practice market**. Data sets you have
imported are listed there too. Press Ctrl+C to stop; your work is saved every two seconds and when you stop. If port 8080 is
taken, add `--server.port=8081`.

### Without a database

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

`MarginCallDemo` (same command, different class name) ignores an odd trade, rides out a gap, then closes one contract of two.
Prices, margins and fees are invented:

```
Filled   BUY  2 ES @ 6000.00   trading P&L $0.00
Filled   BUY  2 CL @ 70.00   trading P&L $0.00
  ES valued at 5999.875 (MID)
  equity $4,968.50   buying power $968.50   maintenance $3,200.00   fees $9.00
REJECTED BUY 2   insufficient buying power: needs $2000.00, has $968.50

One odd ES trade at 5500.00. The order book hasn't moved.
  ES valued at 5999.875 (MID)
  equity $4,968.50   buying power $968.50   maintenance $3,200.00   fees $9.00

The ES bids drop to 5978.00 and the offers stay where they are.
  ES valued at 5999.875 (HELD)
  equity $4,968.50   buying power $968.50   maintenance $3,200.00   fees $9.00

Three seconds later they still haven't come back.
MARGIN CALL   equity $2,781.00 is below $3,200.00: closing 1 of +2 ES
Filled   SELL 1 ES @ 5978.00   trading P&L -$1,100.00
  ES valued at 5978.00 (CLOSING_PRICE)
  equity $2,778.75   buying power -$221.25   maintenance $2,400.00   fees $11.25
```

### With the database

Needs Docker. This starts PostgreSQL on port 5433, runs the database tests, then runs a demo twice:

```bash
docker compose up -d --wait
mvn -Pdatabase package
java -jar persistence/target/persistence-0.7.0-SNAPSHOT.jar
java -jar persistence/target/persistence-0.7.0-SNAPSHOT.jar
```

The second run is a new program that finds the account and carries on:

```
Second run: account found in the database and resumed
  market events replayed 4   cash $4,995.50   fees $4.50   realised P&L $0.00
  holding LONG 2 ES from 6000.00
  working SELL 2 ES at 6002.00, 18 contracts ahead in the queue
Replaying the rest of the market...
  market events replayed 6   cash $5,191.00   fees $9.00   realised P&L $200.00
  flat, no working orders
```

Accounts saved by version 0.6.0 or earlier used different margin rules. They stay in the database, but can't be carried on.

`docker compose down` stops the database and keeps the data; `docker compose down -v` deletes it. To use a different
database, set `TRADESIM_DB_URL`, `TRADESIM_DB_USER` and `TRADESIM_DB_PASSWORD`.

### With real market data

Needs the database running and a [Databento](https://databento.com) account. Downloads cost money or credit, so check first.
In Git Bash or any Unix shell, this asks for your API key without showing it, and forgets it when you close the window:

```bash
read -rsp "Databento key: " DATABENTO_API_KEY && export DATABENTO_API_KEY
alias mdt='java -jar market-data/target/market-data-0.7.0-SNAPSHOT.jar'
mdt cost ES 2026-11-17T00:00 2026-11-17T00:10
mdt download ES 2026-11-17T00:00 2026-11-17T00:10 --max-cost 1.00
mdt import es-nov-17 ES=data/ES-2026-11-17.csv
mdt spreads es-nov-17 ES
mdt replay es-nov-17 ES
```

To trade the data yourself, start the trading screen and choose `es-nov-17`.

Downloads start at 00:00 UTC on a weekday because that is when Databento supplies the full order book. The data is
licensed, so `.gitignore` keeps it out of this repository. Don't republish it, or pictures of the screen showing it.

### With the order book bridge

Install pit-order-book first (run `mvn install` in its folder), then:

```bash
mvn -Ppit-bridge test
```

## How it is tested

137 JUnit tests: 84 in `engine`, 12 in `pit-bridge`, 12 in `persistence`, 13 in `market-data`, 16 in `live`. The ones that carry the most weight:

- **P&L reconciliation.** 100,000 random fills across the five contracts. After every fill, the ledger must agree with
  two calculations that share none of its logic: a cash-flow total, and a slow queue that matches one contract at a time.
- **Account reconciliation.** 200 random accounts trade all five contracts while spreads blow out and bids vanish. After
  every step, equity must match raw money in and out. Each of the 1,249 margin calls is checked by a second, slower version
  of the rules, which tries every number of contracts to confirm that no fewer would have done.
- **Killed mid-save.** A separate program is stopped halfway through a save, once for each of the seven tables it writes to,
  and killed there by the operating system. Nothing half-written may survive. It is also killed at five random moments, and
  the finished account must match one that was never interrupted, row for row. Suggested by Shahryar Yeganeh.
- **Full replay.** 200,000 synthetic order-book messages with a random trader using all seven order types under
  latency. It produces 4,250 fills and 785 reversals, reconciled after each fill, and a second run must match exactly.
- **Crash and resume.** An account is saved, abandoned mid-trade and resumed 41 times. All 10,045 rows it leaves behind must
  be identical to those of an account that was never interrupted.
- **Many orders at once.** 1,600 orders from 32 threads race for enough margin to back four. Exactly four must be accepted.
  The question came up in a discussion with the author of [Open Exchange](https://github.com/openexch).
- **A crowd of traders.** Eight threads send 2,000 random orders, cancels, pauses and closes to one account during a replay.
  The account is then rebuilt from its saved inputs, and every result must match.
- **Importer against an exchange.** A simulated exchange trades and writes files in Databento's format. After each of 39,046
  events, every order must be at the right price, size and place in its queue.
- **Order-book parity.** The engine's book and pit-order-book's must show the same top 10 levels after every message.

## Design

```
browser ──HTTP──> one queue per account, read by the account's own thread; views come back over STOMP
                      │
                      v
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
- **Prices come from the order book, not the last trade.** The time limit on holding a price was suggested by
  [Ziya Emre Bulutlar](https://github.com/openexch): in a real crash the spread stays wide, and a frozen price would hide it.
  The limit runs on market time, so a replay gives the same result at any speed.
- **Nothing is sold into a momentary gap.** While a position's price is being held, a margin call leaves that position alone.
- **A margin call cancels your orders in that instrument**, including stops. A stop for the old size could open a new position.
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
- [x] 6. Spring Boot service with live updates over WebSockets, and a trading screen
- [x] 7. Fair prices for margin, partial margin calls, and a crash test that really kills the program
- [ ] Later: price charts, news summaries, a trading glossary and tutor chatbot

## Libraries

Spring Boot and @stomp/stompjs (Apache 2.0), the PostgreSQL JDBC driver (BSD 2-Clause), and JUnit (EPL 2.0) for tests. Maven
downloads them; none of their code is in this repository.

## About

Built by Andrew Mene-Otubu ([silvertiger1](https://github.com/silvertiger1)). I make the design decisions; the code is
written with AI assistance (Claude). For learning and simulation only. It places no real orders and is not financial advice.

Released under the [MIT License](LICENSE).

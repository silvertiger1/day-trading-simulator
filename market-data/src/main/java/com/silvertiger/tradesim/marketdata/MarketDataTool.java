package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.account.MarginSpec;
import com.silvertiger.tradesim.account.MarkRules;
import com.silvertiger.tradesim.account.RiskLimits;
import com.silvertiger.tradesim.accounting.CmeInstruments;
import com.silvertiger.tradesim.accounting.InstrumentSpec;
import com.silvertiger.tradesim.persistence.AccountSetup;
import com.silvertiger.tradesim.persistence.Database;
import com.silvertiger.tradesim.persistence.LatencySettings;
import com.silvertiger.tradesim.persistence.SimulationStore;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/** Command line for real market data. Run it with no arguments for help. */
public final class MarketDataTool {

    private static final String HELP = """
            Real CME market data for the simulator.

              cost ES 2026-12-15T00:00 2026-12-15T00:10
                  What a download would cost. Free to ask.

              download ES 2026-12-15T00:00 2026-12-15T00:10 --max-cost 1.00
                  Downloads to the data folder, but only if it costs no more than the limit (US dollars).

              import NAME ES=data/ES-2026-12-15.csv [NQ=...]
                  Saves one or more files to the database as one data set.

              replay NAME [ES]
                  Joins the real queue every five seconds and times how long each fill takes.

              spreads NAME [ES]
                  Shows how wide the market gets and for how long, and how the margin rules would treat it.

            Products: ES, NQ, CL, GC, 6E. Times are UTC, and downloads start at 00:00 on a weekday.
            cost and download read your key from the DATABENTO_API_KEY environment variable.""";

    private final Map<String, String> env;
    private final URI databento; // null for the real one
    private final DataSource database;
    private final PrintStream out;

    MarketDataTool(Map<String, String> env, URI databento, DataSource database, PrintStream out) {
        this.env = env;
        this.databento = databento;
        this.database = database;
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(new MarketDataTool(System.getenv(), null, Database.fromEnvironment(), System.out).run(args));
    }

    /** Returns the process exit code. */
    int run(String... args) {
        try {
            switch (args.length == 0 ? "help" : args[0]) {
                case "cost" -> cost(args);
                case "download" -> download(args);
                case "import" -> importFiles(args);
                case "replay" -> replay(args);
                case "spreads" -> spreads(args);
                default -> out.println(HELP);
            }
            return 0;
        } catch (IllegalArgumentException | MarketDataFormatException | IOException e) {
            out.println("Problem: " + (e.getMessage() == null ? e : e.getMessage()));
        } catch (SQLException e) {
            out.println("Database problem: " + e.getMessage());
            if ("08001".equals(e.getSQLState())) out.println("Is it running? Start it with: docker compose up -d --wait");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("Interrupted");
        }
        return 1;
    }

    // ======================================================================================

    private void cost(String[] args) throws IOException, InterruptedException {
        require(args.length == 4, "use: cost ES 2026-12-15T00:00 2026-12-15T00:10");
        DatabentoClient.Request r = request(args);
        BigDecimal cost = client().cost(r);
        describeContract(r);
        out.printf("%s from %s to %s UTC would cost about $%s. Nothing was downloaded or charged.%n", args[1], args[2], args[3], dollars(cost));
    }

    private void download(String[] args) throws IOException, InterruptedException {
        require(args.length == 6 && args[4].equals("--max-cost"),
                "use: download ES 2026-12-15T00:00 2026-12-15T00:10 --max-cost 1.00");
        BigDecimal limit;
        try {
            limit = new BigDecimal(args[5]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--max-cost needs an amount in dollars, such as 1.00");
        }
        DatabentoClient.Request r = request(args);
        Path file = Path.of(env.getOrDefault("TRADESIM_DATA_DIR", "data")).resolve(args[1] + "-" + r.start().toLocalDate() + ".csv");
        out.println("Checking the contract and the price, then downloading...");
        describeContract(r);
        BigDecimal cost = client().download(r, file, limit);
        out.printf(Locale.ROOT, "Saved %s (%.1f MB). Cost about $%s.%n", file, Files.size(file) / 1e6, dollars(cost));
    }

    /** Names the contract, and warns if traders are about to leave it. Only information, so a failure here stops nothing. */
    private void describeContract(DatabentoClient.Request r) throws InterruptedException {
        LocalDate day = r.start().toLocalDate(), until = day.plusDays(8), tomorrow = LocalDate.now(ZoneOffset.UTC).plusDays(1);
        if (until.isAfter(tomorrow)) until = tomorrow;
        try {
            if (!until.isAfter(day)) return;
            List<DatabentoClient.Contract> contracts = client().contracts(r, until);
            if (contracts.isEmpty()) return;
            out.println("Contract: " + contracts.get(0).name());
            if (contracts.size() > 1) {
                DatabentoClient.Contract next = contracts.get(1);
                out.printf("WARNING: most trading moves to %s on %s, within a week of this date. The market is unusual around a%n"
                        + "changeover, so queues here won't be typical. A date at least a week earlier, or after it, is better.%n",
                        next.name(), next.first());
            }
        } catch (IOException | DateTimeParseException e) {
            out.println("Couldn't check which contract this is: " + e.getMessage());
        }
    }

    private void importFiles(String[] args) throws IOException, SQLException {
        require(args.length >= 3, "use: import NAME ES=data/ES-2026-12-15.csv");
        List<DatabentoMboReader> readers = new ArrayList<>();
        try {
            for (int i = 2; i < args.length; i++) {
                int eq = args[i].indexOf('=');
                require(eq > 0, "write each file as PRODUCT=FILE, such as ES=data/ES-2026-12-15.csv");
                Path file = Path.of(args[i].substring(eq + 1));
                require(Files.isRegularFile(file), "there is no file " + file);
                InstrumentSpec instrument = instrument(args[i].substring(0, eq));
                require(readers.stream().noneMatch(r -> r.instrument().equals(instrument)), instrument.symbol() + " is listed twice");
                readers.add(new DatabentoMboReader(file, instrument));
            }
            Database.migrate(database);
            SimulationStore store = new SimulationStore(database);
            require(store.findMarketData(args[1]).isEmpty(), "a data set called " + args[1] + " already exists. Choose another name");
            out.println("Importing...");
            store.importMarketData(args[1], new MergedMarketData(readers));
            for (DatabentoMboReader r : readers) describe(r);
            out.println("Saved as \"" + args[1] + "\"");
        } finally {
            for (DatabentoMboReader r : readers) r.close();
        }
    }

    private void describe(DatabentoMboReader r) {
        ImportStats s = r.stats();
        out.printf(Locale.ROOT, "%s: %,d records, %,d market events, %,d trades, %,d orders in the opening book%n",
                r.instrument().symbol(), s.records(), s.marketEvents(), s.trades(), s.snapshotOrders());
        if (s.marketEvents() > 0) out.printf("  from %s to %s%n", Instant.ofEpochSecond(0, s.firstTs()), Instant.ofEpochSecond(0, s.lastTs()));
        out.printf(Locale.ROOT, "  records that contradict the book: %,d; lost-packet warnings: %,d; snapshot corrections: %,d%n",
                s.anomalies(), s.gapWarnings(), s.snapshotDifferences());
        if (s.tradesWithoutSide() > 0) out.printf(Locale.ROOT, "  %,d trades had no buyer or seller marked, so they can't fill resting orders%n", s.tradesWithoutSide());
        if (s.droppedAtEnd() > 0) out.printf(Locale.ROOT, "  %,d records at the end were half an event and were left out%n", s.droppedAtEnd());
    }

    private void replay(String[] args) throws SQLException {
        require(args.length == 2 || args.length == 3, "use: replay NAME ES");
        InstrumentSpec instrument = instrument(args.length == 3 ? args[2] : "ES");
        Database.migrate(database);
        SimulationStore store = new SimulationStore(database);
        OptionalLong data = store.findMarketData(args[1]);
        require(data.isPresent(), "there is no data set called " + args[1] + ". Import it first");
        int n = 1;
        while (store.findAccount(args[1] + "-demo-" + n).isPresent()) n++;
        // Example margin and fees. Real ones come from a broker and change often.
        // Plenty of cash, so that the measurement never stops for margin.
        AccountSetup setup = new AccountSetup(args[1] + "-demo-" + n, 1_000_000_000, RiskLimits.NONE, List.of(new AccountSetup.Session(
                instrument, new MarginSpec(2_500_000, 2_200_000), 225, LatencySettings.NONE)));
        out.printf("Joining the %s queue every five seconds through \"%s\" (times are UTC)%n", instrument.symbol(), args[1]);
        new QueueDemo(store.open(setup, data.getAsLong()), instrument, out).play();
        out.println("Saved as account \"" + setup.name() + "\"");
    }

    private void spreads(String[] args) throws SQLException {
        require(args.length == 2 || args.length == 3, "use: spreads NAME ES");
        InstrumentSpec instrument = instrument(args.length == 3 ? args[2] : "ES");
        Database.migrate(database);
        SimulationStore store = new SimulationStore(database);
        OptionalLong data = store.findMarketData(args[1]);
        require(data.isPresent(), "there is no data set called " + args[1] + ". Import it first");
        SpreadReport report = new SpreadReport(MarkRules.defaultFor(instrument));
        store.forEachEvent(data.getAsLong(), instrument, report);
        report.print(instrument, out);
    }

    // ======================================================================================

    private DatabentoClient client() {
        String key = env.get("DATABENTO_API_KEY");
        require(key != null && !key.isBlank(), "DATABENTO_API_KEY isn't set. The README shows how to set it without it appearing on screen");
        return databento == null ? new DatabentoClient(key) : new DatabentoClient(databento, key);
    }

    private static DatabentoClient.Request request(String[] args) {
        instrument(args[1]);
        try {
            return new DatabentoClient.Request(args[1], LocalDateTime.parse(args[2]), LocalDateTime.parse(args[3]));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("write times like 2026-12-15T00:10");
        }
    }

    private static InstrumentSpec instrument(String symbol) {
        return CmeInstruments.ALL.stream().filter(i -> i.symbol().equals(symbol)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown product " + symbol + ". Choose ES, NQ, CL, GC or 6E"));
    }

    private static String dollars(BigDecimal amount) {
        return amount.setScale(Math.max(2, Math.min(4, amount.scale())), RoundingMode.UP).toPlainString();
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
}

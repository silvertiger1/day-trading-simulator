package com.silvertiger.tradesim.marketdata;

import com.silvertiger.tradesim.persistence.Database;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The command line from end to end, against a stand-in for Databento. Never contacts the real one. */
class MarketDataToolTest {

    static final String KEY = "db-test-key-that-must-never-be-shown";

    @TempDir Path dir;
    HttpServer server;
    final List<String> requests = new ArrayList<>();
    String price = "0.4321";
    int downloadStatus = 200;
    boolean changeover;
    boolean symbologyDown;
    String payload;

    final PGSimpleDataSource db = (PGSimpleDataSource) Database.fromEnvironment();
    final String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
    final Map<String, String> env = new HashMap<>();
    final ByteArrayOutputStream screen = new ByteArrayOutputStream();

    @BeforeEach void start() throws Exception {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) { s.execute("CREATE SCHEMA " + schema); }
        db.setCurrentSchema(schema);
        payload = new FakeExchange(250_000_000L, 7, 4).run(20_000, 24_000).csv.toString();
        env.put("DATABENTO_API_KEY", KEY);
        env.put("TRADESIM_DATA_DIR", dir.toString());
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v0/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (ex.getRequestURI().getPath().endsWith("symbology.resolve")) {
                // The shape of the reply is from Databento's documentation.
                String d = body.contains("start_date=") ? body.replaceAll(".*start_date=([0-9-]+).*", "$1") : "";
                String text = body.contains("symbols=ES.v.0")
                        ? changeover ? "{\"result\":{\"ES.v.0\":[{\"d0\":\"2025-12-15\",\"d1\":\"2025-12-16\",\"s\":\"101\"},{\"d0\":\"2025-12-16\",\"d1\":\"2025-12-23\",\"s\":\"202\"}]},\"status\":0}"
                                     : "{\"result\":{\"ES.v.0\":[{\"d0\":\"2025-12-15\",\"d1\":\"2025-12-23\",\"s\":\"202\"}]},\"status\":0}"
                        : "{\"result\":{\"x\":[{\"d0\":\"" + d + "\",\"d1\":\"2025-12-23\",\"s\":\"" + (body.contains("symbols=101") ? "ESZ5" : "ESH6") + "\"}]}}";
                byte[] b = text.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(symbologyDown ? 500 : 200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            requests.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + body);
            boolean auth = ("Basic " + java.util.Base64.getEncoder().encodeToString((KEY + ":").getBytes())).equals(ex.getRequestHeaders().getFirst("Authorization"));
            boolean cost = ex.getRequestURI().getPath().endsWith("get_cost");
            byte[] reply = (!auth ? "bad key" : cost ? price : downloadStatus == 200 ? payload : "no").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(!auth ? 401 : cost ? 200 : downloadStatus, reply.length);
            ex.getResponseBody().write(reply);
            ex.close();
        });
        server.start();
    }

    @AfterEach void stop() throws Exception {
        server.stop(0);
        db.setCurrentSchema("public");
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) { s.execute("DROP SCHEMA " + schema + " CASCADE"); }
        assertFalse(screen.toString().contains(KEY), "the key must never be printed");
    }

    String run(int expectedExit, String... args) {
        screen.reset();
        URI uri = URI.create("http://localhost:" + server.getAddress().getPort() + "/v0/");
        int exit = new MarketDataTool(env, uri, db, new PrintStream(screen, true, StandardCharsets.UTF_8)).run(args);
        String text = screen.toString(StandardCharsets.UTF_8);
        assertEquals(expectedExit, exit, text);
        return text;
    }

    @Test
    void fromPriceToTradingOnTheData() throws IOException {
        assertTrue(run(0, "cost", "ES", "2025-12-15T00:00", "2025-12-15T00:10").contains("$0.4321"));
        assertEquals("GET /v0/metadata.get_cost?dataset=GLBX.MDP3&schema=mbo&symbols=ES.v.0&stype_in=continuous"
                + "&start=2025-12-15T00%3A00&end=2025-12-15T00%3A10 ", requests.get(0));

        run(0, "download", "ES", "2025-12-15T00:00", "2025-12-15T00:10", "--max-cost", "0.50");
        assertTrue(requests.get(2).startsWith("POST /v0/timeseries.get_range ") && requests.get(2).endsWith("&encoding=csv"));
        Path file = dir.resolve("ES-2025-12-15.csv");
        assertEquals(payload, Files.readString(file));

        String imported = run(0, "import", "monday", "ES=" + file);
        assertTrue(imported.contains("120 orders in the opening book") && imported.contains("contradict the book: 0"), imported);

        String replay = run(0, "replay", "monday", "ES");
        System.out.println(replay);
        assertTrue(replay.contains("bid at or above offer in 0 of"), replay);
        assertTrue(replay.contains("Filled within a minute") && replay.contains("monday-demo-1"));
        assertTrue(run(0, "replay", "monday").contains("monday-demo-2"));
        String spreads = run(0, "spreads", "monday");
        System.out.println(spreads);
        assertTrue(spreads.contains("ES spread over") && spreads.contains("over 4 ticks isn't trusted"), spreads);
        assertTrue(run(0, "spreads", "monday", "NQ").contains("There is no NQ"));
        assertTrue(run(1, "import", "monday", "ES=" + file).contains("already exists"));
    }

    @Test
    void namesTheContractAndWarnsNearAChangeover() {
        String[] cost = {"cost", "ES", "2025-12-15T00:00", "2025-12-15T00:10"};
        String quiet = run(0, cost);
        assertTrue(quiet.contains("Contract: ESH6") && !quiet.contains("WARNING"), quiet);
        changeover = true;
        String warned = run(0, cost);
        assertTrue(warned.contains("Contract: ESZ5") && warned.contains("moves to ESH6 on 2025-12-16"), warned);
        symbologyDown = true;
        String unknown = run(0, cost);
        assertTrue(unknown.contains("Couldn't check which contract") && unknown.contains("$0.4321"), "still gives the price: " + unknown);
    }

    @Test
    void neverSpendsMoreThanTheLimitOrPaysTwice() throws IOException {
        price = "12.5";
        assertTrue(run(1, "download", "ES", "2025-12-15T00:00", "2025-12-15T14:00", "--max-cost", "5").contains("$12.5, more than your limit of $5"));
        assertEquals(1, requests.size(), "only the free price check");
        Files.writeString(dir.resolve("ES-2025-12-15.csv"), "already here");
        assertTrue(run(1, "download", "ES", "2025-12-15T00:00", "2025-12-15T14:00", "--max-cost", "50").contains("charged again"));
        assertEquals(1, requests.size());
        assertEquals("already here", Files.readString(dir.resolve("ES-2025-12-15.csv")));
    }

    @Test
    void failuresExplainThemselvesAndLeaveNoFile() throws IOException {
        String[] get = {"download", "ES", "2025-12-15T00:00", "2025-12-15T00:10", "--max-cost", "5"};
        downloadStatus = 403;
        assertTrue(run(1, get).contains("try an older date"));
        env.put("DATABENTO_API_KEY", "wrong");
        assertTrue(run(1, get).contains("didn't accept the API key"));
        env.remove("DATABENTO_API_KEY");
        assertTrue(run(1, get).contains("isn't set"));
        try (var files = Files.list(dir)) { assertEquals(0, files.count()); }
        assertTrue(run(1, "cost", "ES", "2025-12-15T14:30", "2025-12-15T14:40").contains("start at 00:00 UTC"));
        assertTrue(run(1, "cost", "ES", "2025-12-14T00:00", "2025-12-14T00:10").contains("Monday to Friday"));
        assertTrue(run(1, "cost", "AAPL", "2025-12-15T00:00", "2025-12-15T00:10").contains("unknown product"));
        assertTrue(run(1, "replay", "nothing").contains("Import it first"));
        assertTrue(run(0).contains("download ES"));
    }
}

package com.silvertiger.tradesim.live;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.messaging.converter.SimpleMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Type;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole program, over real HTTP and a real WebSocket. */
@Timeout(60)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "tradesim.practice-minutes=2")
class LiveApplicationTest {

    static TestSchema db;

    @TestConfiguration
    static class PrivateDatabase {
        @Bean @Primary DataSource testDatabase() throws Exception {
            db = new TestSchema();
            return db.dataSource;
        }
    }

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    @AfterAll static void drop() throws Exception {
        // Spring closes later, and saves. Losing these accounts is fine.
        db.close();
    }

    HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) b.header("Content-Type", "application/json");
        if (headers.length > 0) b.headers(headers);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    String ok(String method, String path, String body) throws Exception {
        HttpResponse<String> r = send(method, path, body);
        assertEquals(200, r.statusCode(), r.body());
        return r.body();
    }

    static long number(String json, String field) {
        Matcher m = Pattern.compile("\"" + field + "\":(-?\\d+)").matcher(json);
        assertTrue(m.find(), field + " in " + json);
        return Long.parseLong(m.group(1));
    }

    StompSession connect(String origin) throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        container.setDefaultMaxTextMessageBufferSize(1_000_000); // the default 8 KB is smaller than one view; browsers have no such limit
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient(container));
        client.setMessageConverter(new SimpleMessageConverter());
        client.setInboundMessageSizeLimit(1_000_000);
        WebSocketHttpHeaders h = new WebSocketHttpHeaders();
        h.setOrigin(origin);
        return client.connectAsync("ws://127.0.0.1:" + port + "/live", h, new StompSessionHandlerAdapter() { }).get(10, TimeUnit.SECONDS);
    }

    @Test
    void tradesFromStartToFinishWithLiveUpdates() throws Exception {
        assertTrue(ok("GET", "/api/catalog", null).contains("\"practice-market\""));
        String first = ok("POST", "/api/sessions", "{\"dataSet\":\"practice-market\"}");
        long id = number(first, "accountId");
        String at = "/api/sessions/" + id;

        BlockingQueue<String> updates = new LinkedBlockingQueue<>();
        StompSession stomp = connect("http://127.0.0.1:" + port);
        stomp.subscribe("/topic/accounts/" + id, new StompFrameHandler() {
            @Override public Type getPayloadType(StompHeaders headers) { return byte[].class; }
            @Override public void handleFrame(StompHeaders headers, Object payload) { updates.add(new String((byte[]) payload, StandardCharsets.UTF_8)); }
        });

        assertTrue(ok("POST", at + "/replay", "{\"action\":\"PLAY\",\"speed\":5}").contains("\"PLAYING\""));
        assertTrue(ok("POST", at + "/orders", "{\"symbol\":\"ES\",\"side\":\"BUY\",\"type\":\"MARKET\",\"qty\":1}").contains("\"accepted\":true"));
        long seq = 0;
        String update;
        do {
            update = updates.poll(10, TimeUnit.SECONDS);
            assertTrue(update != null, "updates keep coming");
            assertTrue(number(update, "seq") > seq, "in order");
            seq = number(update, "seq");
        } while (number(update, "position") != 1);

        String refused = ok("POST", at + "/orders", "{\"symbol\":\"ES\",\"side\":\"BUY\",\"type\":\"MARKET\",\"qty\":11}");
        assertTrue(refused.contains("\"accepted\":false") && refused.contains("\"reason\":\""), refused);
        String resting = ok("POST", at + "/orders", "{\"symbol\":\"ES\",\"side\":\"BUY\",\"type\":\"LIMIT\",\"qty\":1,\"limit\":23000}");
        assertTrue(ok("DELETE", at + "/orders/" + number(resting, "orderId"), null).contains("\"accepted\":true"));
        assertTrue(ok("POST", at + "/close-position", "{\"symbol\":\"ES\"}").contains("\"accepted\":true"));
        assertTrue(ok("POST", at + "/replay", "{\"action\":\"PAUSE\"}").contains("\"PAUSED\""));
        assertEquals(id, number(ok("POST", at + "/open", null), "accountId"));
        stomp.disconnect();
    }

    @Test
    void mistakesGetAnExplanationNotAStackTrace() throws Exception {
        for (String[] bad : new String[][] {
                {"POST", "/api/sessions", "{\"dataSet\":\"nothing\"}", "no market data called nothing"},
                {"GET", "/api/sessions/99999", null, "isn't open"},
                {"POST", "/api/sessions/99999/open", null, "no account 99999"},
                {"POST", "/api/sessions", "{not json", "couldn't be understood"}}) {
            HttpResponse<String> r = send(bad[0], bad[1], bad[2]);
            assertEquals(400, r.statusCode(), r.body());
            assertTrue(r.body().contains(bad[3]) && !r.body().contains("Exception"), r.body());
        }
    }

    @Test
    void servesTheScreen() throws Exception {
        String page = ok("GET", "/", null);
        Matcher files = Pattern.compile("(?:src|href)=\"([^\"]+\\.(?:js|css))\"").matcher(page);
        int n = 0;
        for (; files.find(); n++) assertTrue(ok("GET", files.group(1).startsWith("/") ? files.group(1) : "/" + files.group(1), null).length() > 500);
        assertEquals(3, n);
    }

    @Test
    void otherWebsitesCantTrade() throws Exception {
        String start = "{\"dataSet\":\"practice-market\"}";
        assertEquals(403, send("POST", "/api/sessions", start, "Origin", "https://example.com").statusCode());
        assertEquals(403, send("GET", "/api/catalog", null, "Origin", "http://localhost:3000").statusCode());
        assertEquals(200, send("GET", "/api/catalog", null, "Origin", "http://127.0.0.1:" + port).statusCode());
        assertThrows(ExecutionException.class, () -> connect("https://example.com"));
        // A site can point its own name at this computer, so the name has to be right as well.
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write(("GET /api/catalog HTTP/1.1\r\nHost: evil.example:" + port + "\r\nConnection: close\r\n\r\n").getBytes());
            assertTrue(new BufferedReader(new InputStreamReader(s.getInputStream())).readLine().contains(" 403"));
        }
    }
}

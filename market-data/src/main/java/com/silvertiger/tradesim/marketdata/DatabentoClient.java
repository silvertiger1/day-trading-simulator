package com.silvertiger.tradesim.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The two Databento calls this project needs: what would it cost, and download it. Downloads are charged each time, so
 * one never starts without a price check against a limit, and never overwrites a file.
 */
public final class DatabentoClient {

    /** CME order-by-order data for the most traded contract of a product, from {@code start} up to {@code end}, UTC. */
    public record Request(String product, LocalDateTime start, LocalDateTime end) {
        public Request {
            if (!start.toLocalTime().equals(LocalTime.MIDNIGHT) || start.getDayOfWeek() == DayOfWeek.SATURDAY
                    || start.getDayOfWeek() == DayOfWeek.SUNDAY) {
                throw new IllegalArgumentException("start at 00:00 UTC, Monday to Friday. That is when Databento supplies the full "
                        + "order book, and without it queue positions would be wrong");
            }
            if (!end.isAfter(start)) throw new IllegalArgumentException("the end must be after the start");
        }

        Map<String, String> parameters() {
            Map<String, String> p = new LinkedHashMap<>();
            p.put("dataset", "GLBX.MDP3");
            p.put("schema", "mbo");
            p.put("symbols", product + ".v.0"); // v.0: the contract with the highest volume
            p.put("stype_in", "continuous");
            p.put("start", start.toString());
            p.put("end", end.toString());
            return p;
        }
    }

    private static final URI DATABENTO = URI.create("https://hist.databento.com/v0/");

    private final URI base;
    private final String authorization;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    public DatabentoClient(String apiKey) { this(DATABENTO, apiKey); }

    DatabentoClient(URI base, String apiKey) {
        this.base = base;
        this.authorization = "Basic " + Base64.getEncoder().encodeToString((apiKey.strip() + ":").getBytes(StandardCharsets.UTF_8));
    }

    /** Price in US dollars. Asking is free. */
    public BigDecimal cost(Request r) throws IOException, InterruptedException {
        HttpRequest request = request("metadata.get_cost?" + form(r.parameters())).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        requireOk(response.statusCode(), response.body());
        try {
            return new BigDecimal(response.body().strip());
        } catch (NumberFormatException e) {
            throw new IOException("expected a price from Databento but got: " + shorten(response.body()));
        }
    }

    /**
     * Downloads to {@code file} if it costs no more than {@code maxCost}. The file only appears once it is complete.
     *
     * @return what it cost, by Databento's estimate
     */
    public BigDecimal download(Request r, Path file, BigDecimal maxCost) throws IOException, InterruptedException {
        if (Files.exists(file)) throw new FileAlreadyExistsException(file + " already exists. Downloading again would be charged again");
        BigDecimal cost = cost(r);
        if (cost.compareTo(maxCost) > 0) {
            throw new IllegalArgumentException("this would cost $" + cost.toPlainString() + ", more than your limit of $" + maxCost.toPlainString());
        }
        Map<String, String> p = r.parameters();
        p.put("encoding", "csv");
        HttpRequest request = request("timeseries.get_range")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(p))).build();
        if (file.toAbsolutePath().getParent() != null) Files.createDirectories(file.toAbsolutePath().getParent());
        Path part = file.resolveSibling(file.getFileName() + ".part");
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) requireOk(response.statusCode(), new String(body.readNBytes(2_000), StandardCharsets.UTF_8));
            Files.copy(body, part, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(part, file);
        return cost;
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve(path)).header("Authorization", authorization);
    }

    private static void requireOk(int status, String body) throws IOException {
        if (status == 200) return;
        String hint = switch (status) {
            case 401 -> "Databento didn't accept the API key. ";
            case 402 -> "Databento says payment or credit is needed. ";
            case 403 -> "This account isn't allowed that data. Very recent data needs a licence, so try an older date. ";
            default -> "";
        };
        throw new IOException(hint + "Databento replied " + status + ": " + shorten(body));
    }

    private static String shorten(String s) {
        String t = s.strip();
        return t.length() <= 400 ? t : t.substring(0, 400) + "...";
    }

    private static String form(Map<String, String> p) {
        return p.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}

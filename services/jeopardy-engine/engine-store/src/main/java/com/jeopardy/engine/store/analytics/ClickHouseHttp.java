package com.jeopardy.engine.store.analytics;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Inserts rows into a ClickHouse table over HTTP ({@code JSONEachRow}), no JDBC driver. Every insert carries
 * {@code insert_deduplication_token}, so a retried batch is stored once; credentials travel in headers, never in the
 * URL, and never appear in error messages.
 */
public final class ClickHouseHttp {

    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final DateTimeFormatter DT64 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI base;
    private final String user;
    private final String password;
    private final String database;
    private final Duration timeout;
    private final HttpClient http;

    public ClickHouseHttp(String url, String user, String password, String database, Duration timeout) {
        if (!IDENT.matcher(database).matches()) {
            throw new IllegalArgumentException("ClickHouse database name must be an identifier: " + database);
        }
        this.base = URI.create(url.endsWith("/") ? url : url + "/");
        this.user = user;
        this.password = password;
        this.database = database;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    public static String dateTime64(long epochMs) {
        return DT64.format(Instant.ofEpochMilli(epochMs));
    }

    public boolean ping() {
        try {
            return http.send(HttpRequest.newBuilder(base.resolve("ping")).timeout(timeout).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Inserts {@code rows} (column name to value) into {@code table}, deduplicated by {@code token}. */
    public void insert(String table, List<Map<String, Object>> rows, String token) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        if (!IDENT.matcher(table).matches()) {
            throw new IllegalArgumentException("table must be an identifier: " + table);
        }
        StringBuilder body = new StringBuilder();
        for (Map<String, Object> row : rows) {
            try {
                body.append(JSON.writeValueAsString(row)).append('\n');
            } catch (JsonProcessingException e) {
                throw new IOException("row not serialisable: " + e.getOriginalMessage(), e);
            }
        }
        String query = "INSERT INTO " + database + "." + table + " FORMAT JSONEachRow";
        URI uri = URI.create(base + "?query=" + enc(query) + "&insert_deduplication_token=" + enc(token)
                + "&date_time_input_format=best_effort");
        HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(timeout)
                .header("Content-Type", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        if (user != null && !user.isBlank()) {
            req.header("X-ClickHouse-User", user);
            req.header("X-ClickHouse-Key", password == null ? "" : password);
        }
        HttpResponse<String> r;
        try {
            r = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while writing to ClickHouse", e);
        }
        if (r.statusCode() != 200) {
            String msg = r.body() == null ? "" : r.body().strip();
            throw new IOException("ClickHouse insert into " + table + " failed: HTTP " + r.statusCode() + " "
                    + (msg.length() > 300 ? msg.substring(0, 300) + "..." : msg));
        }
    }

    /** Runs one statement (DDL, ALTER, INSERT ... SELECT) and returns the response body (TSV for a SELECT). */
    public String execute(String sql) throws IOException {
        HttpRequest.Builder req = HttpRequest.newBuilder(base).timeout(timeout.multipliedBy(6))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8));
        if (user != null && !user.isBlank()) {
            req.header("X-ClickHouse-User", user);
            req.header("X-ClickHouse-Key", password == null ? "" : password);
        }
        HttpResponse<String> r;
        try {
            r = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while talking to ClickHouse", e);
        }
        if (r.statusCode() != 200) {
            String msg = r.body() == null ? "" : r.body().strip();
            throw new IOException("ClickHouse statement failed: HTTP " + r.statusCode() + " "
                    + (msg.length() > 300 ? msg.substring(0, 300) + "..." : msg));
        }
        return r.body() == null ? "" : r.body();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}

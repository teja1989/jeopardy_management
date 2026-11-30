package com.jeopardy.processor.archive;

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
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Writes {@code raw_events} over ClickHouse's HTTP interface ({@code JSONEachRow}). No JDBC driver: one POST per chunk.
 *
 * <ul>
 *   <li>Every insert carries {@code insert_deduplication_token}, so retrying the same chunk stores it once (FR-024).</li>
 *   <li>Credentials go in the {@code X-ClickHouse-User}/{@code X-ClickHouse-Key} headers, never in the URL, so they
 *       don't end up in proxy or access logs. Error messages never include them.</li>
 * </ul>
 */
public final class ClickHouseRawEvents {

    static final String COLUMNS = "event_id, event_time, ingest_time, source_topic, source_domain, entity_key, order_id, "
            + "customer_id, process_instance_id, parent_process_instance_id, event_type, is_noise, error_code, "
            + "payload_json, lane_id, source_partition, source_offset";
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final DateTimeFormatter DT64 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Largest request body; a chunk over this is split (large OMS payloads). */
    static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    private final URI base;
    private final String user;
    private final String password;
    private final String table;
    private final Duration timeout;
    private final HttpClient http;

    public ClickHouseRawEvents(String url, String user, String password, String database, Duration timeout) {
        if (!IDENT.matcher(database).matches()) {
            throw new IllegalArgumentException("ClickHouse database name must be an identifier: " + database);
        }
        this.base = URI.create(url.endsWith("/") ? url : url + "/");
        this.user = user;
        this.password = password;
        this.table = database + ".raw_events";
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    public static String dateTime64(long epochMs) {
        return DT64.format(Instant.ofEpochMilli(epochMs));
    }

    /** True when ClickHouse answers {@code /ping}. */
    public boolean ping() {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(base.resolve("ping")).timeout(timeout).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Inserts rows, split into bodies of at most {@link #MAX_BODY_BYTES}. Each part gets its own token derived from
     * {@code dedupToken}, so a retry of the whole call deduplicates part by part.
     */
    public void insert(List<RawRow> rows, String dedupToken) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        List<String> lines = new ArrayList<>(rows.size());
        for (RawRow row : rows) {
            try {
                lines.add(MAPPER.writeValueAsString(row.columns()));
            } catch (JsonProcessingException e) {
                throw new IOException("raw row not serialisable: " + e.getOriginalMessage(), e);
            }
        }
        StringBuilder body = new StringBuilder();
        int part = 0;
        for (String line : lines) {
            if (body.length() > 0 && body.length() + line.length() + 1 > MAX_BODY_BYTES) {
                post(body.toString(), dedupToken + "#" + part++);
                body.setLength(0);
            }
            body.append(line).append('\n');
        }
        post(body.toString(), part == 0 ? dedupToken : dedupToken + "#" + part);
    }

    private void post(String body, String token) throws IOException {
        String query = "INSERT INTO " + table + " (" + COLUMNS + ") FORMAT JSONEachRow";
        URI uri = URI.create(base + "?query=" + enc(query) + "&insert_deduplication_token=" + enc(token)
                + "&date_time_input_format=best_effort");
        HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(timeout)
                .header("Content-Type", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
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
            throw new IOException("ClickHouse insert failed: HTTP " + r.statusCode() + " "
                    + (msg.length() > 300 ? msg.substring(0, 300) + "..." : msg));
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}

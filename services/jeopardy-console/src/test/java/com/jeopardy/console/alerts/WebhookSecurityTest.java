package com.jeopardy.console.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSecurityTest {

    @Test
    @DisplayName("005/FR-032 webhook URLs are encrypted per channel (AES-GCM) and only shown masked")
    void urlsEncryptedAndMasked() {
        ChannelCrypto crypto = new ChannelCrypto("a-channel-key-from-vault-that-is-long-enough");
        String url = "https://contoso.webhook.office.com/webhookb2/secret-path";
        String enc = crypto.encrypt(url, "ops");
        assertThat(enc).doesNotContain("contoso").doesNotContain("secret-path");
        assertThat(crypto.decrypt(enc, "ops")).isEqualTo(url);
        assertThat(crypto.encrypt(url, "ops")).as("random nonce").isNotEqualTo(enc);
        assertThatThrownBy(() -> crypto.decrypt(enc, "other-channel")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ChannelCrypto("another-key-that-is-also-long-enough-000").decrypt(enc, "ops"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ChannelCrypto.mask(url)).isEqualTo("https://contoso.webhook.office.com/****");
    }

    @Test
    @DisplayName("005/FR-032 webhooks only go to allowed hosts over https (no internal addresses)")
    void onlyAllowedHosts() {
        TeamsWebhookConnector c = new TeamsWebhookConnector(new ObjectMapper(), 5, List.of("webhook.office.com", "logic.azure.com"));
        assertThat(c.problem("https://contoso.webhook.office.com/webhookb2/x")).isNull();
        assertThat(c.problem("https://prod-12.westeurope.logic.azure.com/workflows/x")).isNull();
        assertThat(c.problem("dry-run://teams/ops")).isNull();
        assertThat(c.problem("http://contoso.webhook.office.com/x")).contains("https");
        assertThat(c.problem("https://169.254.169.254/latest/meta-data")).contains("not allowed");
        assertThat(c.problem("https://evilwebhook.office.com.attacker.net/x")).contains("not allowed");
        assertThat(c.problem("https://localhost:8443/x")).contains("not allowed");
    }

    private static com.sun.net.httpserver.HttpServer server(java.util.Queue<Integer> codes, java.util.concurrent.atomic.AtomicInteger calls)
            throws java.io.IOException {
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        srv.createContext("/hook", ex -> {
            calls.incrementAndGet();
            int code = codes.isEmpty() ? 200 : codes.poll();
            if (code == 429) {
                ex.getResponseHeaders().add("Retry-After", "2");
            }
            ex.sendResponseHeaders(code, -1);
            ex.close();
        });
        srv.start();
        return srv;
    }

    @Test
    @DisplayName("005/FR-084 a page is not lost to a blip: 5xx, 429 and network errors are retried with back-off; a wrong webhook (4xx) is not")
    void transientFailuresAreRetried() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Long> waits = new java.util.ArrayList<>();
        com.sun.net.httpserver.HttpServer srv = server(new java.util.ArrayDeque<>(List.of(503, 429)), calls);
        try {
            TeamsWebhookConnector c = new TeamsWebhookConnector(new ObjectMapper(), 5, List.of("localhost"));
            c.sleeper = ms -> waits.add(ms) || true;
            String url = "http://localhost:" + srv.getAddress().getPort() + "/hook";
            TeamsWebhookConnector.DeliveryOutcome o = c.send(url, java.util.Map.of("text", "breach"));
            assertThat(o.status()).isEqualTo("SENT");
            assertThat(calls.get()).isEqualTo(3);
            assertThat(waits).as("1 s, then Retry-After 2 s wins over the 4 s step only when longer").containsExactly(1_000L, 4_000L);

            calls.set(0);
            waits.clear();
            srv.stop(0);
            srv = server(new java.util.ArrayDeque<>(List.of(404, 404, 404, 404)), calls);
            url = "http://localhost:" + srv.getAddress().getPort() + "/hook";
            o = c.send(url, java.util.Map.of("text", "breach"));
            assertThat(o.status()).isEqualTo("FAILED");
            assertThat(o.httpStatus()).isEqualTo(404);
            assertThat(calls.get()).as("a wrong webhook is not retried").isEqualTo(1);

            calls.set(0);
            srv.stop(0);
            srv = server(new java.util.ArrayDeque<>(List.of(500, 500, 500, 500, 500)), calls);
            url = "http://localhost:" + srv.getAddress().getPort() + "/hook";
            o = c.send(url, java.util.Map.of("text", "breach"));
            assertThat(o.status()).isEqualTo("FAILED");
            assertThat(calls.get()).as("gives up after 4 attempts").isEqualTo(4);
        } finally {
            srv.stop(0);
        }
    }
}

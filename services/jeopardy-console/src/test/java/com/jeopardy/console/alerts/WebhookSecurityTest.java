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
}

package com.jeopardy.console.alerts;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts Teams webhook URLs at rest (spec 005, FR-032): AES-256-GCM, a random 96-bit nonce per value, the channel ID
 * as associated data (a value can't be copied to another channel). The key ({@code channel-key} in
 * {@code secret/jeopardy/<env>/console}) is hashed to 256 bits, so any long random string works.
 */
@Component
public class ChannelCrypto {

    private static final String PREFIX = "v1:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public ChannelCrypto(@Value("${jeopardy.console.alerts.channel-key}") String secret) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException("jeopardy.console.alerts.channel-key must be at least 32 characters (from Vault)");
        }
        try {
            this.key = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String encrypt(String plain, String channelId) {
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            c.updateAAD(channelId.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[nonce.length + ct.length];
            System.arraycopy(nonce, 0, out, 0, nonce.length);
            System.arraycopy(ct, 0, out, nonce.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not encrypt the webhook URL", e);
        }
    }

    public String decrypt(String stored, String channelId) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            throw new IllegalStateException("webhook URL of channel " + channelId + " is not encrypted");
        }
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
            c.updateAAD(channelId.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("webhook URL of channel " + channelId + " can't be decrypted (wrong key?)", e);
        }
    }

    /** What the API shows instead of the URL: scheme and host only. */
    public static String mask(String url) {
        if (url == null) {
            return null;
        }
        if (url.startsWith("dry-run://")) {
            return url;
        }
        try {
            java.net.URI u = java.net.URI.create(url);
            return u.getScheme() + "://" + u.getHost() + "/****";
        } catch (IllegalArgumentException e) {
            return "****";
        }
    }
}

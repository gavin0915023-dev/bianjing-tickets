package com.scenic.ticketing.security;

import com.scenic.ticketing.config.AppProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Handles AES-256-GCM PII encryption at rest, deterministic HMAC-SHA256 indexing for phone lookup,
 * PII masking, and constant-time HMAC-SHA256 verification for async payment webhooks.
 */
@Service
public class CryptoService {

    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;

    private final SecretKeySpec aesKey;
    private final byte[] hmacKeyBytes;
    private final byte[] webhookSecretBytes;
    private final SecureRandom secureRandom = new SecureRandom();

    public CryptoService(AppProperties properties) {
        String b64Key = properties.getSecurity().getDataEncryptionKey();
        byte[] keyBytes;
        if (b64Key == null || b64Key.isBlank()) {
            keyBytes = "test-only-32-byte-aes-256-key!!!".getBytes(StandardCharsets.UTF_8);
        } else {
            keyBytes = Base64.getDecoder().decode(b64Key);
        }
        this.aesKey = new SecretKeySpec(keyBytes, "AES");
        this.hmacKeyBytes = keyBytes;

        String wh = properties.getSecurity().getPaymentWebhookSecret();
        if (wh == null || wh.isBlank()) {
            wh = "test-only-webhook-secret-key-24+";
        }
        this.webhookSecretBytes = wh.getBytes(StandardCharsets.UTF_8);
    }

    public String encryptPii(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            return "v1:" + Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt PII", ex);
        }
    }

    public String decryptPii(String encrypted) {
        if (encrypted == null || encrypted.isBlank()) {
            return null;
        }
        try {
            String raw = encrypted.startsWith("v1:") ? encrypted.substring(3) : encrypted;
            byte[] combined = Base64.getDecoder().decode(raw);
            byte[] iv = new byte[GCM_IV_LENGTH];
            byte[] ciphertext = new byte[combined.length - GCM_IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH);
            System.arraycopy(combined, GCM_IV_LENGTH, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decrypt PII", ex);
        }
    }

    public String hmacIndex(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return hmacSha256Hex(hmacKeyBytes, value.trim());
    }

    public String signPaymentCallback(String timestamp, String nonce, String rawBody) {
        String canonical = timestamp + "." + nonce + "." + rawBody;
        return hmacSha256Hex(webhookSecretBytes, canonical);
    }

    public boolean verifyPaymentCallbackSignature(String timestamp, String nonce, String rawBody, String signatureHex) {
        if (timestamp == null || nonce == null || rawBody == null || signatureHex == null || signatureHex.isBlank()) {
            return false;
        }
        String expected = signPaymentCallback(timestamp, nonce, rawBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHex.trim().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    public String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) {
            return "***";
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    public String maskIdCard(String idCard) {
        if (idCard == null || idCard.length() < 8) {
            return "***";
        }
        return idCard.substring(0, 3) + "***********" + idCard.substring(idCard.length() - 4);
    }

    private String hmacSha256Hex(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 failed", ex);
        }
    }
}

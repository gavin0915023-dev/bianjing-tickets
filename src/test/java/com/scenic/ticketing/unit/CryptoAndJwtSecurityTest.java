package com.scenic.ticketing.unit;

import com.scenic.ticketing.config.AppProperties;
import com.scenic.ticketing.security.CryptoService;
import com.scenic.ticketing.security.JwtService;
import com.scenic.ticketing.security.RateLimitFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CryptoAndJwtSecurityTest {

    private AppProperties validProps() {
        AppProperties p = new AppProperties();
        p.getSecurity().setJwtSecret("super-strong-jwt-secret-key-for-unit-tests-0123456789");
        p.getSecurity().setDataEncryptionKey(Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes()));
        p.getSecurity().setPaymentWebhookSecret("webhook-signing-secret-0123456789");
        p.getSecurity().setStrictSecretValidation(true);
        return p;
    }

    @Test
    void startupRejectsMissingOrWeakSecrets() {
        AppProperties bad = new AppProperties();
        bad.getSecurity().setStrictSecretValidation(true);
        assertThatThrownBy(bad::validate).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aesGcmEncryptsWithUniqueIvAndDetectsTampering() {
        CryptoService crypto = new CryptoService(validProps());
        String c1 = crypto.encryptPii("13800138000");
        String c2 = crypto.encryptPii("13800138000");
        assertThat(c1).isNotEqualTo(c2);
        assertThat(crypto.decryptPii(c1)).isEqualTo("13800138000");
        assertThat(crypto.decryptPii(c2)).isEqualTo("13800138000");

        // Tamper ciphertext
        String tampered = c1.substring(0, c1.length() - 2) + "AA";
        assertThatThrownBy(() -> crypto.decryptPii(tampered)).isInstanceOf(IllegalStateException.class);

        // Masking
        assertThat(crypto.maskPhone("13800138000")).isEqualTo("138****8000");
        assertThat(crypto.maskIdCard("110101199001011234")).isEqualTo("110***********1234");
    }

    @Test
    void hmacCallbackSignatureRejectsTamperedBodyOrNonce() {
        CryptoService crypto = new CryptoService(validProps());
        String body = "{\"orderNo\":\"ORD1\",\"amountCents\":6000}";
        String sig = crypto.signPaymentCallback("1765160000", "nonce-1", body);

        assertThat(crypto.verifyPaymentCallbackSignature("1765160000", "nonce-1", body, sig)).isTrue();
        assertThat(crypto.verifyPaymentCallbackSignature("1765160000", "nonce-2", body, sig)).isFalse();
        assertThat(crypto.verifyPaymentCallbackSignature("1765160000", "nonce-1", body.replace("6000", "1"), sig)).isFalse();
        assertThat(crypto.verifyPaymentCallbackSignature("1765160000", "nonce-1", body, "deadbeef")).isFalse();
    }

    @Test
    void jwtIssuesAndRejectsTamperedToken() {
        JwtService jwt = new JwtService(validProps());
        String token = jwt.issueToken(42L, "alice", "USER");
        var parsed = jwt.parseToken(token);
        assertThat(parsed).isPresent();
        assertThat(parsed.get().userId()).isEqualTo(42L);
        assertThat(parsed.get().role()).isEqualTo("USER");

        assertThat(jwt.parseToken(token + "tamper")).isEmpty();
    }

    @Test
    void rateLimitIpExtractionResistsXForwardedForSpoofing() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.19.0.1");
        req.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9");
        req.addHeader("X-Real-IP", "203.0.113.9");
        assertThat(RateLimitFilter.extractClientIp(req)).isEqualTo("203.0.113.9");

        // Even without X-Real-IP, rightmost XFF hop is selected rather than client-spoofed leftmost IP
        MockHttpServletRequest req2 = new MockHttpServletRequest();
        req2.addHeader("X-Forwarded-For", "9.9.9.9, 198.51.100.42");
        assertThat(RateLimitFilter.extractClientIp(req2)).isEqualTo("198.51.100.42");
    }
}

package com.sujistudy.auth;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class TokenServiceTest {
    private static final String SECRET = "test-jwt-secret";
    private static final Instant NOW = Instant.parse("2026-11-28T00:00:00Z");
    private final TokenService tokens = tokensAt(NOW);

    @Test
    void roundTripsSignedClaims() {
        var claims = tokens.verify(tokens.issue(42L, "alice", "USER"));

        assertEquals(42L, claims.userId());
        assertEquals("alice", claims.username());
        assertEquals("USER", claims.role());
        assertEquals(NOW.getEpochSecond(), claims.issuedAt());
        assertEquals(NOW.plusSeconds(3600).getEpochSecond(), claims.expiresAt());
        assertEquals(1, claims.tokenVersion());
        assertEquals(TokenService.TokenType.SESSION, claims.type());
    }

    @Test
    void signsCurrentVersionAndGivesPreviewItsOwnExpiration() {
        var session = tokens.verify(tokens.issue(42L, "alice", "USER", 7));
        String previewToken = tokens.issuePreview(42L, "alice", "USER", 7);
        var preview = tokens.verify(previewToken);

        assertEquals(7, session.tokenVersion());
        assertEquals(7, preview.tokenVersion());
        assertEquals(TokenService.TokenType.PREVIEW, preview.type());
        assertEquals(NOW.plusSeconds(300).getEpochSecond(), preview.expiresAt());
        assertThrows(IllegalArgumentException.class, () -> tokensAt(NOW.plusSeconds(300)).verify(previewToken));
    }

    @Test
    void usesConfiguredPreviewLifetime() {
        var custom = new TokenService(SECRET, 1, 45, Clock.fixed(NOW, ZoneOffset.UTC));

        var preview = custom.verify(custom.issuePreview(42L, "alice", "USER", 1));

        assertEquals(NOW.plusSeconds(45).getEpochSecond(), preview.expiresAt());
    }

    @Test
    void verifiesLegacyClaimsAsVersionOneSession() throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}"
                .getBytes(StandardCharsets.UTF_8));
        String payload = encoder.encodeToString(("{\"sub\":\"42\",\"name\":\"alice\",\"role\":\"USER\",\"iat\":"
                + NOW.getEpochSecond() + ",\"exp\":" + NOW.plusSeconds(3600).getEpochSecond() + "}")
                .getBytes(StandardCharsets.UTF_8));
        String content = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String token = content + "." + encoder.encodeToString(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));

        var claims = tokens.verify(token);

        assertEquals(42L, claims.userId());
        assertEquals(1, claims.tokenVersion());
        assertEquals(TokenService.TokenType.SESSION, claims.type());
    }

    @Test
    void rejectsExpiredTokenAtExpirationTime() {
        String token = tokens.issue(42L, "alice", "USER");

        assertThrows(IllegalArgumentException.class, () -> tokensAt(NOW.plusSeconds(3600)).verify(token));
    }

    @Test
    void rejectsTamperedSignature() {
        String token = tokens.issue(42L, "alice", "USER");
        int signatureStart = token.lastIndexOf('.') + 1;
        char changed = token.charAt(signatureStart) == 'A' ? 'B' : 'A';
        String tampered = token.substring(0, signatureStart) + changed + token.substring(signatureStart + 1);

        assertThrows(IllegalArgumentException.class, () -> tokens.verify(tampered));
    }

    private static TokenService tokensAt(Instant instant) {
        return new TokenService(SECRET, 1, Clock.fixed(instant, ZoneOffset.UTC));
    }
}

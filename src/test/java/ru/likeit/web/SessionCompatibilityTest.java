package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.Test;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

class SessionCompatibilityTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void legacyCookieWithoutVersionStaysValidUntilPasswordChange() {
        JwtService jwt = new JwtService(SECRET);
        SecretKey key = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
        String legacy = Jwts.builder()
                .subject("7")
                .claim("username", "ann")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key)
                .compact();

        JwtService.Session session = jwt.parseSession(legacy);
        assertNotNull(session);
        assertEquals(7, session.userId());
        assertNull(session.tokenVersion());
        assertTrue(AuthInterceptor.tokenStillValid(session.tokenVersion(), 0));
        assertFalse(AuthInterceptor.tokenStillValid(session.tokenVersion(), 1));
    }

    @Test
    void shortSecretStillSigns() {
        JwtService jwt = new JwtService("dev-secret-change-me");
        JwtService.Session session = jwt.parseSession(jwt.sign(1, "admin", 0));
        assertNotNull(session);
        assertEquals(1, session.userId());
        assertEquals(0, session.tokenVersion());
    }

    @Test
    void freshTokenCarriesVersion() {
        JwtService jwt = new JwtService(SECRET);
        JwtService.Session session = jwt.parseSession(jwt.sign(3, "ann", 2));
        assertNotNull(session);
        assertEquals(2, session.tokenVersion());
        assertTrue(AuthInterceptor.tokenStillValid(2, 2));
        assertFalse(AuthInterceptor.tokenStillValid(2, 3));
    }
}

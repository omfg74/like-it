package ru.likeit.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Date;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/** Подпись и разбор JWT для cookie-сессий (HS256). */
@Service
public class JwtService {

    private static final long TTL_MS = 30L * 24 * 3600 * 1000;

    private final SecretKey key;

    public JwtService(@Value("${app.jwt-secret}") String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            // Короткий секрет усиливаем до 32 байт, чтобы HS256 принял ключ
            try {
                bytes = MessageDigest.getInstance("SHA-256").digest(bytes);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        this.key = Keys.hmacShaKeyFor(bytes);
    }

    /** tokenVersion пишется в claim ver и сверяется с users.token_version. */
    public String sign(long userId, String username, int tokenVersion) {
        Date now = new Date();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("username", username)
                .claim("ver", tokenVersion)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + TTL_MS))
                .signWith(key)
                .compact();
    }

    /**
     * Сессия из токена или null, если токен отсутствует/невалиден.
     * tokenVersion == null — cookie, выданная до появления ver. Такие cookie
     * ещё действительны, пока пароль не меняли (версия в базе равна 0).
     */
    public Session parseSession(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            var payload = Jwts.parser().verifyWith(key).build()
                    .parseSignedClaims(token).getPayload();
            long userId = Long.parseLong(payload.getSubject());
            Integer version = null;
            Object raw = payload.get("ver");
            if (raw instanceof Number n) version = n.intValue();
            return new Session(userId, version);
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }

    public record Session(long userId, Integer tokenVersion) {
    }
}

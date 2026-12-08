package com.knowcache.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * JWT（HS256）签发与解析。claims：sub=username、uid=用户 id、username、role、nickname。
 * 过期 knowcache.security.ttl-seconds（默认 7200 = 2h，契约 F01/D2）。
 */
@Component
public class JwtService {

    public static final String CLAIM_UID = "uid";
    public static final String CLAIM_USERNAME = "username";
    public static final String CLAIM_ROLE = "role";
    public static final String CLAIM_NICKNAME = "nickname";

    private final SecretKey key;
    private final long ttlSeconds;

    public JwtService(@Value("${knowcache.security.jwt-secret}") String secret,
                      @Value("${knowcache.security.ttl-seconds:7200}") long ttlSeconds) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("knowcache.security.jwt-secret 至少 32 字节（HS256 要求）");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = ttlSeconds;
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    public String issue(Long uid, String username, String nickname, String role) {
        Date now = new Date();
        return Jwts.builder()
                .subject(username)
                .claim(CLAIM_UID, uid)
                .claim(CLAIM_USERNAME, username)
                .claim(CLAIM_NICKNAME, nickname == null ? "" : nickname)
                .claim(CLAIM_ROLE, role)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + ttlSeconds * 1000))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * 解析并校验签名/有效期。
     *
     * @throws JwtException token 无效、过期、签名不符（调用方统一转 40100）
     */
    public Claims parse(String token) {
        return Jwts.parser().verifyWith(key).build()
                .parseSignedClaims(token)
                .getPayload();
    }
}

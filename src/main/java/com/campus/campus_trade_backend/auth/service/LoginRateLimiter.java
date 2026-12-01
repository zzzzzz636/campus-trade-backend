package com.campus.campus_trade_backend.auth.service;

import com.campus.campus_trade_backend.security.RedisWindowRateLimiter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class LoginRateLimiter {
    private static final String MESSAGE = "登录尝试过于频繁，请一分钟后再试";
    private final Map<String, ArrayDeque<Long>> attempts = new ConcurrentHashMap<>();
    private final Clock clock;
    private final StringRedisTemplate redis;
    private final boolean local;
    private final SecretKeySpec keySpec;
    private final int maxPerMinute;

    @Autowired
    public LoginRateLimiter(StringRedisTemplate redis, Environment environment, SecretKey jwtSecretKey,
                            @Value("${campus.auth.login-max-per-minute:15}") int maxPerMinute) {
        this(redis, environment.acceptsProfiles(Profiles.of("local")), Clock.systemUTC(),
                new SecretKeySpec(hmac(jwtSecretKey, "campus-trade-login-rate-v1"), "HmacSHA256"),
                maxPerMinute);
    }

    LoginRateLimiter(StringRedisTemplate redis, boolean local, Clock clock, SecretKeySpec keySpec, int maxPerMinute) {
        this.redis = redis;
        this.local = local;
        this.clock = clock;
        this.keySpec = keySpec;
        this.maxPerMinute = Math.max(1, maxPerMinute);
    }

    public void check(String rawEmail) {
        String normalized = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        String key = "ct:rate:login:" + HexFormat.of().formatHex(hmac(keySpec, normalized));
        if (!local) {
            RedisWindowRateLimiter.check(redis, key, maxPerMinute, MESSAGE);
            return;
        }
        long now = clock.millis();
        ArrayDeque<Long> window = attempts.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= now - 60_000) window.removeFirst();
            if (window.size() >= maxPerMinute) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, MESSAGE);
            }
            window.addLast(now);
        }
    }

    private static byte[] hmac(SecretKey key, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法初始化登录限流摘要", exception);
        }
    }
}

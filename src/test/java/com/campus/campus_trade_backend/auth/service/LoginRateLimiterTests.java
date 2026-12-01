package com.campus.campus_trade_backend.auth.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LoginRateLimiterTests {
    private static final SecretKeySpec KEY = new SecretKeySpec(
            "01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8), "HmacSHA256");

    @Test
    void blocksBurstAttemptsCaseInsensitivelyAndRecoversAfterOneMinute() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        LoginRateLimiter limiter = new LoginRateLimiter(null, true, clock, KEY, 2);

        limiter.check("Alice@Campus.edu");
        limiter.check("  alice@campus.edu ");
        ResponseStatusException blocked = assertThrows(ResponseStatusException.class,
                () -> limiter.check("alice@campus.edu"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, blocked.getStatusCode());

        // 其他账号独立计数。
        limiter.check("bob@campus.edu");

        clock.advanceSeconds(61);
        limiter.check("alice@campus.edu");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisModeHashesEmailInsteadOfStoringPlaintextKey() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        when(redis.execute(any(RedisScript.class), keys.capture(), any(), any())).thenReturn(1L);

        LoginRateLimiter limiter = new LoginRateLimiter(redis, false, Clock.systemUTC(), KEY, 10);
        limiter.check("secret@campus.edu");

        String redisKey = keys.getValue().get(0);
        assertTrue(redisKey.startsWith("ct:rate:login:"));
        assertFalse(redisKey.contains("secret@campus.edu"));
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) { this.current = initial; }

        void advanceSeconds(long seconds) { this.current = this.current.plusSeconds(seconds); }

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }
}

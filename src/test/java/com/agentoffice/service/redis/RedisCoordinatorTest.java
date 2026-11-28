package com.agentoffice.service.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentoffice.config.RedisProperties;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class RedisCoordinatorTest {
    private final StringRedisTemplate template = mock(StringRedisTemplate.class);

    private RedisCoordinator coordinator(boolean enabled) {
        return new RedisCoordinator(template, new RedisProperties(enabled, "test", Duration.ofSeconds(30), Duration.ofSeconds(5)), new ObjectMapper());
    }

    @Test void disabledBypassesRedisAndLoadsOrigin() {
        AtomicInteger calls = new AtomicInteger();
        String value = coordinator(false).cached("x", String.class, Duration.ofSeconds(5), () -> "v" + calls.incrementAndGet());
        assertThat(value).isEqualTo("v1");
        verifyNoInteractions(template);
    }

    @Test void duplicateIdempotencyKeyIsNotClaimedTwice() {
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        when(values.get(anyString())).thenReturn("same");
        assertThat(coordinator(true).claim("publish", "request-0001", "same", Duration.ofDays(1))).isFalse();
    }

    @Test void reusedKeyWithDifferentBodyConflicts() {
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        when(values.get(anyString())).thenReturn("old");
        assertThatThrownBy(() -> coordinator(true).claim("publish", "request-0001", "new", Duration.ofDays(1)))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.CONFLICT));
    }

    @Test void exceedingRateLimitReturns429Code() {
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.increment(anyString())).thenReturn(3L);
        assertThatThrownBy(() -> coordinator(true).requirePermit("test", "global", 2, Duration.ofMinutes(1)))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
    }
}

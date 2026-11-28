package com.agentoffice.service.redis;

import com.agentoffice.config.RedisProperties;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** Redis primitives dùng chung. Cache fail-open; lock, rate limit và idempotency fail-closed khi Redis đã được bật. */
@Service
public class RedisCoordinator {
    private static final Logger log = LoggerFactory.getLogger(RedisCoordinator.class);
    private static final DefaultRedisScript<Long> COMPARE_DELETE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end", Long.class);
    private static final DefaultRedisScript<Long> COMPARE_EXPIRE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end", Long.class);

    public record Lease(String key, String token) {}

    private final StringRedisTemplate redis;
    private final RedisProperties props;
    private final ObjectMapper mapper;

    public RedisCoordinator(StringRedisTemplate redis, RedisProperties props, ObjectMapper mapper) {
        this.redis = redis;
        this.props = props;
        this.mapper = mapper;
    }

    public boolean enabled() { return props.enabled(); }

    public Optional<Lease> tryLock(String name, Duration ttl) {
        if (!enabled()) return Optional.of(new Lease("", "disabled"));
        String key = key("lock", name);
        String token = UUID.randomUUID().toString();
        try {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, token, ttl))
                    ? Optional.of(new Lease(key, token)) : Optional.empty();
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    public boolean renew(Lease lease, Duration ttl) {
        if (!enabled()) return true;
        try {
            Long n = redis.execute(COMPARE_EXPIRE, Collections.singletonList(lease.key()), lease.token(), String.valueOf(ttl.toMillis()));
            return n != null && n == 1;
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    public void unlock(Lease lease) {
        if (!enabled() || lease.key().isEmpty()) return;
        try {
            redis.execute(COMPARE_DELETE, Collections.singletonList(lease.key()), lease.token());
        } catch (RuntimeException e) {
            log.warn("Không giải phóng được Redis lock {}: {}", lease.key(), e.getClass().getSimpleName());
        }
    }

    /** Fixed-window limiter. */
    public void requirePermit(String operation, String subject, int limit, Duration window) {
        if (!enabled()) return;
        String key = key("rate", operation + ":" + safe(subject));
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1) redis.expire(key, window);
            if (count != null && count > limit)
                throw new AppException(ErrorCode.RATE_LIMITED, "Thao tác quá nhanh, hãy thử lại sau", java.util.Map.of("retryAfterSeconds", window.toSeconds()));
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    /** Claim một idempotency key. false nghĩa là cùng request đã được nhận; cùng key nhưng body khác trả conflict. */
    public boolean claim(String operation, String idempotencyKey, String fingerprint, Duration ttl) {
        if (!enabled()) return true;
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{8,100}"))
            throw new AppException(ErrorCode.VALIDATION, "Idempotency-Key phải dài 8-100 ký tự và chỉ gồm chữ, số, . _ : -");
        try {
            String key = key("idem", operation + ":" + idempotencyKey);
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, fingerprint, ttl))) return true;
            String existing = redis.opsForValue().get(key);
            if (fingerprint.equals(existing)) return false;
            throw new AppException(ErrorCode.CONFLICT, "Idempotency-Key đã được dùng cho nội dung khác");
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    public void forgetClaim(String operation, String idempotencyKey, String fingerprint) {
        if (!enabled() || idempotencyKey == null) return;
        try {
            redis.execute(COMPARE_DELETE, Collections.singletonList(key("idem", operation + ":" + idempotencyKey)), fingerprint);
        } catch (RuntimeException e) {
            log.warn("Không xoá được idempotency claim {}: {}", operation, e.getClass().getSimpleName());
        }
    }

    public <T> T cached(String name, Class<T> type, Duration ttl, Supplier<T> loader) {
        if (!enabled()) return loader.get();
        String key = key("cache", name);
        try {
            String hit = redis.opsForValue().get(key);
            if (hit != null) return mapper.readValue(hit, type);
        } catch (RedisConnectionFailureException e) {
            log.warn("Redis cache không sẵn sàng, đọc nguồn gốc: {}", e.getClass().getSimpleName());
            return loader.get();
        } catch (JsonProcessingException e) {
            log.warn("Bỏ cache Redis hỏng {}", key);
            try { redis.delete(key); } catch (RuntimeException ignored) { }
        } catch (RuntimeException e) {
            log.warn("Redis cache lỗi, đọc nguồn gốc: {}", e.getClass().getSimpleName());
            return loader.get();
        }
        T value = loader.get();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(value), ttl);
        } catch (Exception e) {
            log.warn("Không ghi được Redis cache {}: {}", key, e.getClass().getSimpleName());
        }
        return value;
    }

    public <T> List<T> cachedList(String name, Class<T> type, Duration ttl, Supplier<List<T>> loader) {
        if (!enabled()) return loader.get();
        String key = key("cache", name);
        try {
            String hit = redis.opsForValue().get(key);
            if (hit != null) return mapper.readValue(hit, mapper.getTypeFactory().constructCollectionType(List.class, type));
        } catch (Exception e) {
            log.warn("Redis list cache lỗi, đọc nguồn gốc: {}", e.getClass().getSimpleName());
        }
        List<T> value = loader.get();
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(value), ttl);
        } catch (Exception e) {
            log.warn("Không ghi được Redis cache {}: {}", key, e.getClass().getSimpleName());
        }
        return value;
    }

    private String key(String kind, String name) { return props.namespace() + ":v1:" + kind + ":" + name; }

    private static String safe(String value) { return value == null ? "global" : value.replaceAll("[^A-Za-z0-9._:-]", "_"); }

    private static AppException unavailable(RuntimeException e) {
        return new AppException(ErrorCode.REDIS_UNAVAILABLE, "Redis không sẵn sàng; thao tác được dừng để tránh chạy trùng", null, e);
    }
}

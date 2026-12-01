package com.campus.campus_trade_backend.product.service;

import com.campus.campus_trade_backend.product.dto.ProductDetailResponse;
import com.campus.campus_trade_backend.product.entity.ProductEntity;
import com.campus.campus_trade_backend.product.mapper.ProductMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** 仅缓存公开在售详情；商品能否成交始终由订单事务中的 MySQL 状态决定。 */
@Component
public class ProductDetailCache {
    private static final Logger log = LoggerFactory.getLogger(ProductDetailCache.class);
    private static final String EMPTY = "#missing";
    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            Long.class);
    private static final DefaultRedisScript<Long> EVICT = new DefaultRedisScript<>(
            "local generation = redis.call('INCR', KEYS[2]); redis.call('DEL', KEYS[1]); return generation",
            Long.class);
    private static final DefaultRedisScript<Long> STORE_IF_GENERATION = new DefaultRedisScript<>(
            "if (redis.call('GET', KEYS[2]) or '0') ~= ARGV[1] then return 0 end; " +
                    "redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3]); return 1",
            Long.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final ProductMapper products;
    private final boolean enabled;
    private final boolean validateOnHit;
    private final long ttlMinSeconds;
    private final long ttlMaxSeconds;
    private final long emptyTtlMinSeconds;
    private final long emptyTtlMaxSeconds;
    private final long redisCooldownNanos;
    private volatile long skipRedisUntil;

    @Autowired
    public ProductDetailCache(StringRedisTemplate redis, ObjectMapper json, ProductMapper products,
                              @Value("${campus.product.detail-cache.enabled:false}") boolean enabled,
                              @Value("${campus.product.detail-cache.validate-on-hit:false}") boolean validateOnHit,
                              @Value("${campus.product.detail-cache.ttl-min:30s}") Duration ttlMin,
                              @Value("${campus.product.detail-cache.ttl-max:60s}") Duration ttlMax,
                              @Value("${campus.product.detail-cache.empty-ttl-min:10s}") Duration emptyTtlMin,
                              @Value("${campus.product.detail-cache.empty-ttl-max:20s}") Duration emptyTtlMax,
                              @Value("${campus.product.detail-cache.redis-cooldown:5s}") Duration redisCooldown) {
        this.redis = redis;
        this.json = json;
        this.products = products;
        this.enabled = enabled;
        this.validateOnHit = validateOnHit;
        this.ttlMinSeconds = positiveSeconds(ttlMin);
        this.ttlMaxSeconds = positiveSeconds(ttlMax);
        this.emptyTtlMinSeconds = positiveSeconds(emptyTtlMin);
        this.emptyTtlMaxSeconds = positiveSeconds(emptyTtlMax);
        if (ttlMinSeconds > ttlMaxSeconds || emptyTtlMinSeconds > emptyTtlMaxSeconds) {
            throw new IllegalArgumentException("商品缓存 TTL 最小值不能大于最大值");
        }
        this.redisCooldownNanos = redisCooldown.toNanos();
    }

    public Optional<ProductDetailResponse> get(long id, Supplier<Optional<ProductDetailResponse>> loader) {
        // 事务中的一致性读可能持有旧的 MySQL 快照；也不能把未提交修改写入全局缓存。
        if (!enabled || TransactionSynchronizationManager.isActualTransactionActive() || coolingDown()) {
            return loader.get();
        }
        String key = key(id);
        String generationKey = key + ":generation";
        Optional<ProductDetailResponse> cached;
        try { cached = read(key, id); }
        catch (CacheUnavailable unavailable) { return loader.get(); }
        if (cached != null) return cached;

        String lockKey = key + ":lock";
        String token = UUID.randomUUID().toString();
        boolean locked;
        try {
            locked = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lockKey, token, Duration.ofSeconds(5)));
        } catch (RuntimeException unavailable) {
            log.warn("商品详情缓存不可用，回源 MySQL: {}", unavailable.getClass().getSimpleName());
            markUnavailable();
            return loader.get();
        }
        if (!locked) {
            for (int attempt = 0; attempt < 4; attempt++) {
                try { Thread.sleep(40L * (attempt + 1)); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return loader.get();
                }
                try { cached = read(key, id); }
                catch (CacheUnavailable unavailable) { return loader.get(); }
                if (cached != null) return cached;
            }
            // 锁持有者超时/崩溃时仍能读取；这里不写缓存，避免并发回填。
            return loader.get();
        }
        try {
            try { cached = read(key, id); }
            catch (CacheUnavailable unavailable) { return loader.get(); }
            if (cached != null) return cached;
            for (int attempt = 0; attempt < 2; attempt++) {
                String generation;
                try {
                    generation = redis.opsForValue().get(generationKey);
                } catch (RuntimeException unavailable) {
                    log.warn("商品详情缓存代数读取失败，回源 MySQL: {}", unavailable.getClass().getSimpleName());
                    markUnavailable();
                    return loader.get();
                }
                Optional<ProductDetailResponse> loaded = loader.get();
                if (loaded.isPresent() && !isPublicDetail(loaded.get(), id)) return loaded;
                try {
                    String value = loaded.isPresent() ? json.writeValueAsString(loaded.get()) : EMPTY;
                    long ttl = loaded.isPresent()
                            ? randomSeconds(ttlMinSeconds, ttlMaxSeconds)
                            : randomSeconds(emptyTtlMinSeconds, emptyTtlMaxSeconds);
                    // 写事务提交后的 INCR + DEL 与这里的比较和 SET 都在 Redis 内原子执行。
                    Long stored = redis.execute(STORE_IF_GENERATION, List.of(key, generationKey),
                            generation == null ? "0" : generation, value, Long.toString(ttl));
                    if (Long.valueOf(1).equals(stored)) return loaded;
                } catch (RuntimeException unavailable) {
                    log.warn("商品详情缓存写入失败，已使用 MySQL 结果: {}", unavailable.getClass().getSimpleName());
                    markUnavailable();
                    return loaded;
                }
            }
            // 连续发生修改时只回源，不在本次请求里继续争抢缓存。
            return loader.get();
        } finally {
            try { redis.execute(UNLOCK, List.of(lockKey), token); }
            catch (RuntimeException unavailable) {
                log.warn("商品详情缓存锁释放失败，等待 TTL 自动恢复: {}", unavailable.getClass().getSimpleName());
                markUnavailable();
            }
        }
    }

    private Optional<ProductDetailResponse> read(String key, long id) {
        String raw;
        try {
            raw = redis.opsForValue().get(key);
        } catch (RuntimeException unavailable) {
            log.warn("商品详情缓存读取失败，回源 MySQL: {}", unavailable.getClass().getSimpleName());
            markUnavailable();
            throw new CacheUnavailable();
        }
        if (raw == null) return null;
        if (EMPTY.equals(raw)) return Optional.empty();
        ProductDetailResponse value;
        try { value = json.readValue(raw, ProductDetailResponse.class); }
        catch (RuntimeException corrupt) {
            log.warn("商品详情缓存格式错误，回源 MySQL", corrupt);
            deleteIfEqual(key, raw);
            return null;
        }
        if (value != null && isPublicDetail(value, id)
                && (!validateOnHit || isCurrent(value, id))) return Optional.of(value);
        deleteIfEqual(key, raw);
        return null;
    }

    private static boolean isPublicDetail(ProductDetailResponse value, long id) {
        return Objects.equals(value.id(), id) && "ON_SALE".equals(value.status());
    }

    private boolean isCurrent(ProductDetailResponse value, long id) {
        if (!Objects.equals(value.id(), id) || !"ON_SALE".equals(value.status())) return false;
        ProductEntity stamp = products.findOnSaleStamp(id);
        return stamp != null && Objects.equals(value.version(), stamp.getVersion())
                && Objects.equals(value.sellerNickname(), stamp.getSellerNickname());
    }

    public void evictAfterCommit(long id) {
        if (!enabled) return;
        afterCommit(() -> evict(id));
    }

    public void evictSellerAfterCommit(long sellerId) {
        if (!enabled) return;
        afterCommit(() -> evictSeller(sellerId));
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }

    private void evict(long id) {
        if (coolingDown()) return;
        String key = key(id);
        try {
            redis.execute(EVICT, List.of(key, key + ":generation"));
        } catch (RuntimeException unavailable) {
            // Redis 故障时无法保证立即失效；公开展示最多保留到短 TTL，交易仍由 MySQL 判断。
            log.warn("商品详情缓存失效失败 productId={} error={}", id,
                    unavailable.getClass().getSimpleName());
            markUnavailable();
        }
    }

    private void evictSeller(long sellerId) {
        long afterId = 0;
        try {
            while (true) {
                List<Long> ids = products.listIdsBySellerAfter(sellerId, afterId, 200);
                if (ids.isEmpty()) return;
                ids.forEach(this::evict);
                afterId = ids.get(ids.size() - 1);
                if (ids.size() < 200) return;
            }
        } catch (RuntimeException databaseUnavailable) {
            log.warn("卖家昵称变更后无法批量失效商品详情 sellerId={}", sellerId, databaseUnavailable);
        }
    }

    private void deleteIfEqual(String key, String observedValue) {
        try { redis.execute(UNLOCK, List.of(key), observedValue); }
        catch (RuntimeException unavailable) {
            log.warn("商品详情缓存损坏值删除失败 key={} error={}", key,
                    unavailable.getClass().getSimpleName());
            markUnavailable();
        }
    }

    private static String key(long id) {
        return "campus:product:detail:v2:" + id;
    }

    private static long positiveSeconds(Duration duration) {
        long seconds = duration.toSeconds();
        if (seconds <= 0) throw new IllegalArgumentException("商品缓存 TTL 必须至少为 1 秒");
        return seconds;
    }

    private static long randomSeconds(long min, long max) {
        return min + ThreadLocalRandom.current().nextLong(max - min + 1);
    }

    private boolean coolingDown() {
        return skipRedisUntil != 0 && System.nanoTime() - skipRedisUntil < 0;
    }

    private void markUnavailable() {
        skipRedisUntil = System.nanoTime() + redisCooldownNanos;
    }

    private static class CacheUnavailable extends RuntimeException { }
}

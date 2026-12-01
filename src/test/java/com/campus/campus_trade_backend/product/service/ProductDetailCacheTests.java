package com.campus.campus_trade_backend.product.service;

import com.campus.campus_trade_backend.product.dto.ProductDetailResponse;
import com.campus.campus_trade_backend.product.entity.ProductEntity;
import com.campus.campus_trade_backend.product.mapper.ProductMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ProductDetailCacheTests {
    private final MemoryRedis redis = new MemoryRedis();
    private final AtomicInteger dbVersion = new AtomicInteger(1);
    private final AtomicReference<String> dbNickname = new AtomicReference<>("卖家");
    private final AtomicBoolean onSale = new AtomicBoolean(true);
    private final AtomicInteger stampReads = new AtomicInteger();
    private final ProductMapper mapper = (ProductMapper) Proxy.newProxyInstance(
            ProductMapper.class.getClassLoader(), new Class<?>[]{ProductMapper.class},
            (proxy, method, args) -> {
                if (method.getName().equals("listIdsBySellerAfter")) {
                    return (long) args[1] == 0 ? List.of(16L) : List.of();
                }
                if (!method.getName().equals("findOnSaleStamp") || !onSale.get()) return null;
                stampReads.incrementAndGet();
                ProductEntity stamp = new ProductEntity();
                stamp.setVersion(dbVersion.get());
                stamp.setSellerNickname(dbNickname.get());
                return stamp;
            });
    private final ProductDetailCache cache = new ProductDetailCache(redis, new ObjectMapper(), mapper,
            true, false, Duration.ofSeconds(30), Duration.ofSeconds(60),
            Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofMillis(80));

    @Test
    void missThenHitUsesNoMysqlStampAndEvictionReloadsCurrentDetail() {
        AtomicInteger loads = new AtomicInteger();
        assertEquals(1, cache.get(11, () -> {
            loads.incrementAndGet();
            return Optional.of(detail(11, 1));
        }).orElseThrow().version());
        assertEquals(1, cache.get(11, () -> {
            loads.incrementAndGet();
            return Optional.of(detail(11, 1));
        }).orElseThrow().version());
        assertEquals(1, loads.get());
        assertEquals(0, stampReads.get());
        dbVersion.set(2);
        cache.evictAfterCommit(11);
        assertEquals(2, cache.get(11, () -> {
            loads.incrementAndGet();
            return Optional.of(detail(11, 2));
        }).orElseThrow().version());
        assertEquals(2, loads.get());
        assertEquals(0, stampReads.get());
    }

    @Test
    void validationModeRetainsOldPerHitMysqlCheckForComparison() {
        ProductDetailCache validated = new ProductDetailCache(redis, new ObjectMapper(), mapper,
                true, true, Duration.ofSeconds(30), Duration.ofSeconds(60),
                Duration.ofSeconds(10), Duration.ofSeconds(20), Duration.ofMillis(80));
        validated.get(21, () -> Optional.of(detail(21, 1)));
        assertEquals(1, validated.get(21, () -> Optional.of(detail(21, 1))).orElseThrow().version());
        assertEquals(1, stampReads.get());
        dbVersion.set(2);
        assertEquals(2, validated.get(21, () -> Optional.of(detail(21, 2))).orElseThrow().version());
        assertEquals(2, stampReads.get());
    }

    @Test
    void oldDatabaseReadIsNotWrittenBackAfterConcurrentEdit() {
        AtomicInteger loads = new AtomicInteger();
        var result = cache.get(15, () -> {
            if (loads.incrementAndGet() == 1) {
                dbVersion.set(2); // 模拟首次 MySQL 读取后，另一事务完成编辑。
                cache.evictAfterCommit(15);
                return Optional.of(detail(15, 1));
            }
            return Optional.of(detail(15, 2));
        });
        assertEquals(2, result.orElseThrow().version());
        assertEquals(2, loads.get());
        assertTrue(redis.values.get("campus:product:detail:v2:15").contains("\"version\":2"));
    }

    @Test
    void sellerNicknameChangeInvalidatesCachedPublicPresentation() {
        cache.get(16, () -> Optional.of(detail(16, 1)));
        dbNickname.set("新昵称");
        cache.evictSellerAfterCommit(1);
        var current = cache.get(16, () -> Optional.of(detail(16, 1, "新昵称")));
        assertEquals("新昵称", current.orElseThrow().sellerNickname());
    }

    @Test
    void failedRedisDeletionCanServeStalePublicDetailUntilTtl() throws Exception {
        cache.get(17, () -> Optional.of(detail(17, 1)));
        dbVersion.set(2);
        redis.unavailable = true;
        cache.evictAfterCommit(17); // 模拟数据库已提交而 Redis 暂时不可达。
        redis.unavailable = false;
        Thread.sleep(120);
        assertEquals(1, cache.get(17, () -> Optional.of(detail(17, 2))).orElseThrow().version());
        redis.values.remove("campus:product:detail:v2:17"); // 模拟短 TTL 到期。
        assertEquals(2, cache.get(17, () -> Optional.of(detail(17, 2))).orElseThrow().version());
    }

    @Test
    void failedEvictionCanLeaveBoundedStaleOnSalePresentation() throws Exception {
        cache.get(18, () -> Optional.of(detail(18, 1)));
        onSale.set(false);
        redis.unavailable = true;
        cache.evictAfterCommit(18);
        redis.unavailable = false;
        Thread.sleep(120);
        assertEquals("ON_SALE", cache.get(18, Optional::empty).orElseThrow().status());
        redis.values.remove("campus:product:detail:v2:18");
        assertTrue(cache.get(18, Optional::empty).isEmpty());
    }

    @Test
    void redisRecoveryResumesCacheAfterShortCooldown() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        redis.unavailable = true;
        cache.get(19, () -> { loads.incrementAndGet(); return Optional.of(detail(19, 1)); });
        redis.unavailable = false;
        cache.get(19, () -> { loads.incrementAndGet(); return Optional.of(detail(19, 1)); });
        assertEquals(2, loads.get());
        Thread.sleep(120);
        cache.get(19, () -> { loads.incrementAndGet(); return Optional.of(detail(19, 1)); });
        cache.get(19, () -> { loads.incrementAndGet(); return Optional.of(detail(19, 1)); });
        assertEquals(3, loads.get());
    }

    @Test
    void negativeCacheAndRedisOutageFallBack() {
        AtomicInteger loads = new AtomicInteger();
        assertTrue(cache.get(12, () -> { loads.incrementAndGet(); return Optional.empty(); }).isEmpty());
        assertTrue(cache.get(12, () -> { loads.incrementAndGet(); return Optional.empty(); }).isEmpty());
        assertEquals(1, loads.get());
        redis.unavailable = true;
        assertTrue(cache.get(12, () -> { loads.incrementAndGet(); return Optional.empty(); }).isEmpty());
        assertEquals(2, loads.get());
        redis.unavailable = false;
        cache.evictAfterCommit(12);
        assertTrue(cache.get(12, () -> { loads.incrementAndGet(); return Optional.empty(); }).isEmpty());
        assertEquals(3, loads.get());
    }

    @Test
    void evictionOnlyRunsAfterCommit() {
        cache.get(13, () -> Optional.of(detail(13, 1)));
        String key = "campus:product:detail:v2:13";
        assertNotNull(redis.values.get(key));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            cache.evictAfterCommit(13);
            assertNotNull(redis.values.get(key));
            // 回滚不调用 afterCommit；缓存原值不受未提交事务影响。
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertNotNull(redis.values.get(key));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            cache.evictAfterCommit(13);
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(synchronization -> synchronization.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertNull(redis.values.get(key));
    }

    @Test
    void concurrentMissUsesOneRebuilder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        try {
            Future<Optional<ProductDetailResponse>> first = pool.submit(() -> cache.get(14, () -> {
                loads.incrementAndGet();
                loading.countDown();
                try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return Optional.of(detail(14, 1));
            }));
            assertTrue(loading.await(2, TimeUnit.SECONDS));
            Future<Optional<ProductDetailResponse>> second = pool.submit(() -> cache.get(14, () -> {
                loads.incrementAndGet();
                return Optional.of(detail(14, 1));
            }));
            release.countDown();
            assertEquals(1, first.get(3, TimeUnit.SECONDS).orElseThrow().version());
            assertEquals(1, second.get(3, TimeUnit.SECONDS).orElseThrow().version());
            assertEquals(1, loads.get());
        } finally { pool.shutdownNow(); }
    }

    private static ProductDetailResponse detail(long id, int version) {
        return detail(id, version, "卖家");
    }

    private static ProductDetailResponse detail(long id, int version, String nickname) {
        return new ProductDetailResponse(id, version, 1L, nickname, 1L, "教材", "教材",
                "二手教材", BigDecimal.TEN, "GOOD", "ON_SALE", List.of(),
                LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private static class MemoryRedis extends StringRedisTemplate {
        final Map<String, String> values = new ConcurrentHashMap<>();
        volatile boolean unavailable;
        @SuppressWarnings("unchecked")
        private final ValueOperations<String, String> ops = (ValueOperations<String, String>) Proxy.newProxyInstance(
                ValueOperations.class.getClassLoader(), new Class<?>[]{ValueOperations.class},
                (proxy, method, args) -> {
                    if (unavailable) throw new IllegalStateException("Redis unavailable");
                    String key = (String) args[0];
                    return switch (method.getName()) {
                        case "get" -> values.get(key);
                        case "set" -> { values.put(key, (String) args[1]); yield null; }
                        case "setIfAbsent" -> values.putIfAbsent(key, (String) args[1]) == null;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
        @Override public ValueOperations<String, String> opsForValue() { return ops; }
        @Override public Boolean delete(String key) {
            if (unavailable) throw new IllegalStateException("Redis unavailable");
            return values.remove(key) != null;
        }
        @SuppressWarnings("unchecked")
        @Override public synchronized <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            if (unavailable) throw new IllegalStateException("Redis unavailable");
            String source = script.getScriptAsString();
            long result;
            if (source.contains("INCR")) {
                long generation = Long.parseLong(values.getOrDefault(keys.get(1), "0")) + 1;
                values.put(keys.get(1), Long.toString(generation));
                values.remove(keys.get(0));
                result = generation;
            } else if (source.contains("ARGV[3]")) {
                String generation = values.getOrDefault(keys.get(1), "0");
                if (generation.equals(args[0])) {
                    values.put(keys.get(0), (String) args[1]);
                    result = 1;
                } else result = 0;
            } else {
                result = values.remove(keys.get(0), args[0]) ? 1 : 0;
            }
            return (T) Long.valueOf(result);
        }
    }
}

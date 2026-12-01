package com.campus.campus_trade_backend;

import com.campus.campus_trade_backend.auth.service.AuthService;
import com.campus.campus_trade_backend.order.service.OrderService;
import com.campus.campus_trade_backend.product.dto.ConditionLevel;
import com.campus.campus_trade_backend.product.dto.CreateProductRequest;
import com.campus.campus_trade_backend.product.dto.ProductDetailResponse;
import com.campus.campus_trade_backend.product.dto.UpdateProductRequest;
import com.campus.campus_trade_backend.product.entity.ProductEntity;
import com.campus.campus_trade_backend.product.mapper.ProductImageMapper;
import com.campus.campus_trade_backend.product.mapper.ProductMapper;
import com.campus.campus_trade_backend.product.service.ProductDetailCache;
import com.campus.campus_trade_backend.product.service.ProductImageService;
import com.campus.campus_trade_backend.product.service.ProductService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Testcontainers(disabledWithoutDocker = true)
@EnabledIfSystemProperty(named = "campus.cache.tests", matches = "true")
@ActiveProfiles("mysql")
@SpringBootTest(properties = {
        "CAMPUS_DB_PASSWORD=integration-test-only",
        "CAMPUS_JWT_SECRET=QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE=",
        "campus.product.detail-cache.enabled=true",
        "campus.storage.upload-dir=${java.io.tmpdir}/campus-trade-cache-integration-images"
})
class MySqlRedisProductCacheIntegrationTests {
    @Container @ServiceConnection static final MySQLContainer MYSQL =
            new MySQLContainer(DockerImageName.parse("mysql:8.4"))
                    .withDatabaseName("campus_trade").withUsername("campus_trade")
                    .withPassword("integration-test-only");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);

    @DynamicPropertySource static void endpoints(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }

    @Autowired ProductService products;
    @Autowired ProductImageService images;
    @Autowired ProductDetailCache detailCache;
    @MockitoSpyBean ProductMapper productMapper;
    @MockitoSpyBean ProductImageMapper imageMapper;
    @Autowired AuthService auth;
    @Autowired OrderService orders;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    @Test
    void publicCacheEvictsOnEditReservationReleaseAndDownShelfButNotRollback() {
        long seller = user();
        long buyer = user();
        long id = products.create(request("教材"), seller);
        String key = key(id);
        assertEquals("教材", products.findById(id).orElseThrow().title());
        assertNotNull(redis.opsForValue().get(key));
        assertEquals("教材", products.findById(id).orElseThrow().title());

        transactions.executeWithoutResult(status -> {
            products.update(id, seller, update(0, "回滚编辑"));
            status.setRollbackOnly();
        });
        assertNotNull(redis.opsForValue().get(key));
        assertEquals("教材", products.findById(id).orElseThrow().title());

        products.update(id, seller, update(0, "新版教材"));
        assertNull(redis.opsForValue().get(key));
        assertEquals("新版教材", products.findById(id).orElseThrow().title());

        long orderId = orders.create(id, buyer).id();
        assertNull(redis.opsForValue().get(key));
        assertTrue(products.findById(id).isEmpty());
        assertTrue(products.findVisibleById(id, seller).isPresent());
        assertTrue(products.findVisibleById(id, buyer).isEmpty());

        orders.cancel(orderId, buyer);
        assertEquals("ON_SALE", products.findById(id).orElseThrow().status());
        products.takeDown(id, seller);
        assertTrue(products.findById(id).isEmpty());
        assertTrue(products.findVisibleById(id, seller).isPresent());
        products.relist(id, seller);
        assertTrue(products.findById(id).isPresent());
    }

    @Test
    void uncommittedDetailIsNeverPublishedToSharedCache() {
        long seller = user();
        long id = products.create(request("已提交标题"), seller);
        String key = key(id);
        transactions.executeWithoutResult(status -> {
            products.update(id, seller, update(0, "未提交标题"));
            assertEquals("未提交标题", products.findById(id).orElseThrow().title());
            assertNull(redis.opsForValue().get(key));
            status.setRollbackOnly();
        });
        assertEquals("已提交标题", products.findById(id).orElseThrow().title());
        assertFalse(redis.opsForValue().get(key).contains("未提交标题"));
    }

    @Test
    void rejectionExpiryAndCompletionKeepPublicCacheAlignedWithMysql() {
        long seller = user();
        long buyer = user();
        long id = products.create(request("缓存状态测试"), seller);
        String key = key(id);
        products.findById(id);
        long rejected = orders.create(id, buyer).id();
        orders.reject(rejected, seller, null);
        assertEquals("ON_SALE", products.findById(id).orElseThrow().status());

        long expiring = orders.create(id, buyer).id();
        jdbc.update("UPDATE trade_order SET expires_at = DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND) WHERE id = ?",
                expiring);
        assertTrue(orders.expirePendingOrders(20) >= 1);
        assertEquals("ON_SALE", products.findById(id).orElseThrow().status());

        long completed = orders.create(id, buyer).id();
        orders.accept(completed, seller, null);
        orders.complete(completed, buyer);
        assertNull(redis.opsForValue().get(key));
        assertTrue(products.findById(id).isEmpty());
        assertEquals("SOLD", products.findVisibleById(id, seller).orElseThrow().status());
    }

    @Test
    void warmPublicDetailDoesNotInvokeProductOrImageMapper() {
        long id = products.create(request("热缓存读路径"), user());
        products.findById(id).orElseThrow();
        Long ttl = redis.getExpire(key(id), TimeUnit.SECONDS);
        assertNotNull(ttl);
        assertTrue(ttl >= 0 && ttl <= 60);
        clearInvocations(productMapper, imageMapper);
        assertEquals("热缓存读路径", products.findById(id).orElseThrow().title());
        verify(productMapper, never()).findOnSaleById(id);
        verify(productMapper, never()).findOnSaleStamp(id);
        verify(imageMapper, never()).listByProductId(id);
    }

    @Test
    void missingProductUsesShortNegativeTtlAndOneMysqlRead() {
        long missingId = 900000000L;
        clearInvocations(productMapper);
        assertTrue(products.findById(missingId).isEmpty());
        assertTrue(products.findById(missingId).isEmpty());
        verify(productMapper, times(1)).findOnSaleById(missingId);
        Long ttl = redis.getExpire(key(missingId), TimeUnit.SECONDS);
        assertNotNull(ttl);
        assertTrue(ttl >= 0 && ttl <= 20);
    }

    @Test
    @Timeout(15)
    void manyReadersRebuildOneColdDetail() throws Exception {
        long id = products.create(request("热点商品"), user());
        redis.delete(key(id));
        clearInvocations(productMapper);
        var pool = Executors.newFixedThreadPool(10);
        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<ProductDetailResponse>>();
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("并发读取未启动");
                    return products.findById(id).orElseThrow();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) assertEquals("热点商品", future.get(5, TimeUnit.SECONDS).title());
            verify(productMapper, times(1)).findOnSaleById(id);
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void imageAndNicknameChangesEvictPublicDetailAfterCommit() {
        long seller = user();
        long id = products.create(request("带图片商品"), seller);
        String key = key(id);
        products.findById(id).orElseThrow();
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        var uploaded = images.upload(id, seller,
                List.of(new MockMultipartFile("files", "photo.png", "image/png", png)));
        assertNull(redis.opsForValue().get(key));
        assertEquals(1, products.findById(id).orElseThrow().images().size());
        images.delete(id, uploaded.get(0).id(), seller);
        assertNull(redis.opsForValue().get(key));
        assertTrue(products.findById(id).orElseThrow().images().isEmpty());

        auth.updateNickname(seller, "更新后的卖家");
        assertNull(redis.opsForValue().get(key));
        assertEquals("更新后的卖家", products.findById(id).orElseThrow().sellerNickname());
    }

    @Test
    @Timeout(15)
    void committedEditDuringMissCannotRefillOldValue() throws Exception {
        long seller = user();
        long id = products.create(request("旧标题"), seller);
        ProductDetailResponse old = products.findById(id).orElseThrow();
        redis.delete(key(id));
        CountDownLatch loadedOld = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> detailCache.get(id, () -> {
                if (loads.incrementAndGet() == 1) {
                    loadedOld.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("更新未完成");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return Optional.of(old);
                }
                return Optional.of(directDetail(id));
            }).orElseThrow());
            assertTrue(loadedOld.await(5, TimeUnit.SECONDS));
            products.update(id, seller, update(0, "新标题"));
            resume.countDown();
            assertEquals("新标题", future.get(5, TimeUnit.SECONDS).title());
            assertEquals("新标题", products.findById(id).orElseThrow().title());
            assertTrue(redis.opsForValue().get(key(id)).contains("新标题"));
            assertEquals(2, loads.get());
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void stalePublicCacheCannotReserveProductTwice() {
        long seller = user();
        long buyer = user();
        long otherBuyer = user();
        long id = products.create(request("只能卖一次"), seller);
        products.findById(id).orElseThrow();
        String stale = redis.opsForValue().get(key(id));
        orders.create(id, buyer);
        // 模拟 Redis 失效失败后仍有旧的公开展示；订单资格仍由 MySQL 行锁与条件更新决定。
        redis.opsForValue().set(key(id), stale, Duration.ofSeconds(30));
        assertEquals("ON_SALE", products.findById(id).orElseThrow().status());
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> orders.create(id, otherBuyer));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM trade_order WHERE product_id = ?", Long.class, id));
    }

    @Test
    void corruptJsonAndExpiredLockRecoverWithoutPoisoningDetail() {
        long id = products.create(request("可恢复商品"), user());
        String key = key(id);
        redis.opsForValue().set(key, "{invalid", Duration.ofSeconds(20));
        assertEquals("可恢复商品", products.findById(id).orElseThrow().title());
        assertTrue(redis.opsForValue().get(key).contains("可恢复商品"));

        redis.delete(key);
        redis.opsForValue().set(key + ":lock", "abandoned", Duration.ofMillis(100));
        assertEquals("可恢复商品", products.findById(id).orElseThrow().title());
        assertEquals("可恢复商品", products.findById(id).orElseThrow().title());
        assertNotNull(redis.opsForValue().get(key));
    }

    @Test
    @Timeout(30)
    void redisPauseFallsBackToMysqlAndRecovers() throws Exception {
        long id = products.create(request("Redis 故障降级"), user());
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertEquals("Redis 故障降级", products.findById(id).orElseThrow().title());
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        Thread.sleep(5200); // 测试配置的 Redis 故障冷却期为 5 秒。
        assertEquals("Redis 故障降级", products.findById(id).orElseThrow().title());
        assertNotNull(redis.opsForValue().get(key(id)));
    }

    private ProductDetailResponse directDetail(long id) {
        ProductEntity product = productMapper.findOnSaleById(id);
        return new ProductDetailResponse(product.getId(), product.getVersion(), product.getSellerId(),
                product.getSellerNickname(), product.getCategoryId(), product.getCategoryName(),
                product.getTitle(), product.getDescription(), product.getPrice(),
                product.getConditionLevel(), product.getStatus(), List.of(),
                product.getCreatedAt(), product.getUpdatedAt());
    }

    private static String key(long id) {
        return "campus:product:detail:v2:" + id;
    }

    private long user() {
        String email = UUID.randomUUID() + "@example.invalid";
        jdbc.update("INSERT INTO app_user (email, password_hash, nickname, status, created_at) "
                + "VALUES (?, 'integration-test-only', '卖家', 'ACTIVE', CURRENT_TIMESTAMP)", email);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE email = ?", Long.class, email);
    }

    private static CreateProductRequest request(String title) {
        return new CreateProductRequest(1L, title, "二手教材", new BigDecimal("30.00"), ConditionLevel.GOOD);
    }

    private static UpdateProductRequest update(int version, String title) {
        return new UpdateProductRequest(version, 1L, title, "二手教材", new BigDecimal("30.00"), ConditionLevel.GOOD);
    }
}

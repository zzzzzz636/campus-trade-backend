package com.campus.campus_trade_backend.product.search;

import com.campus.campus_trade_backend.product.entity.ProductEntity;
import com.campus.campus_trade_backend.product.mapper.ProductSearchSnapshotMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ElasticsearchProductIndexTests {
    private static final String EMPTY_SEARCH = "{\"hits\":{\"total\":{\"value\":0},\"hits\":[]}}";
    private HttpServer server;

    @AfterEach void closeServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void concurrentSearchesCheckAliasOnlyOnce() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        start(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/_alias/campus-products")) {
                checks.incrementAndGet();
                respond(exchange, 200, "{\"campus-products-000001\":{\"aliases\":{\"campus-products\":{}}}} ");
            } else respond(exchange, 200, EMPTY_SEARCH);
        });
        var index = index(mock(ProductSearchSnapshotMapper.class));
        var executor = Executors.newFixedThreadPool(12);
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 24; i++) {
                tasks.add(executor.submit(() -> index.searchCandidates("book", null, null, null, 0, 10)));
            }
            for (var task : tasks) task.get();
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, checks.get());
    }

    @Test
    void failedInitializationCanRecoverOnNextRequest() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        start(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/_alias/campus-products")) {
                if (checks.incrementAndGet() == 1) respond(exchange, 503, "{\"error\":{\"type\":\"unavailable\"}}");
                else respond(exchange, 200, "{\"campus-products-000001\":{\"aliases\":{}}}");
            } else respond(exchange, 200, EMPTY_SEARCH);
        });
        var index = index(mock(ProductSearchSnapshotMapper.class));
        assertThrows(IllegalStateException.class, () -> index.searchCandidates("book", null, null, null, 0, 10));
        assertEquals(0, index.searchCandidates("book", null, null, null, 0, 10).total());
        assertEquals(2, checks.get());
    }

    @Test
    void deletedAliasTriggersOneControlledRecovery() throws Exception {
        AtomicInteger aliasGets = new AtomicInteger();
        AtomicInteger searches = new AtomicInteger();
        AtomicInteger creations = new AtomicInteger();
        start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/_alias/campus-products")) {
                int call = aliasGets.incrementAndGet();
                if (call == 1) respond(exchange, 200, "{\"campus-products-000001\":{\"aliases\":{}}}");
                else respond(exchange, 404, "{\"error\":{\"type\":\"aliases_not_found_exception\"}}");
            } else if (path.equals("/campus-products/_search")) {
                if (searches.incrementAndGet() == 1) respond(exchange, 200, EMPTY_SEARCH);
                else if (searches.get() == 2) respond(exchange, 404,
                        "{\"error\":{\"type\":\"index_not_found_exception\"}}");
                else respond(exchange, 200, EMPTY_SEARCH);
            } else if (path.equals("/campus-products-000001")) {
                respond(exchange, 400, "{\"error\":{\"type\":\"resource_already_exists_exception\"}}");
            } else if (path.equals("/_aliases")) {
                creations.incrementAndGet();
                respond(exchange, 200, "{\"acknowledged\":true}");
            } else throw new AssertionError(path);
        });
        var index = index(mock(ProductSearchSnapshotMapper.class));
        index.searchCandidates("book", null, null, null, 0, 10);
        index.searchCandidates("book", null, null, null, 0, 10);
        index.searchCandidates("book", null, null, null, 0, 10);
        assertEquals(4, searches.get()); // 包含一次 404 后的有界重试。
        assertEquals(1, creations.get());
        assertEquals(3, aliasGets.get());
    }

    @Test
    void onlyVerifiedOlderVersionConflictIsIdempotent() throws Exception {
        AtomicInteger getDocument = new AtomicInteger();
        AtomicInteger indexCalls = new AtomicInteger();
        start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/_alias/campus-products")) {
                respond(exchange, 200, "{\"campus-products-000001\":{\"aliases\":{}}}");
            } else if (path.equals("/campus-products/_doc/42") && "PUT".equals(exchange.getRequestMethod())) {
                int call = indexCalls.incrementAndGet();
                String type = call == 2 ? "document_parsing_exception" : "version_conflict_engine_exception";
                respond(exchange, 409, "{\"error\":{\"type\":\"" + type + "\"}}");
            } else if (path.equals("/campus-products/_doc/42")) {
                getDocument.incrementAndGet();
                respond(exchange, 200, "{\"_version\":" + (indexCalls.get() == 3 ? 3 : 4) + "}");
            } else throw new AssertionError(path);
        });
        ProductSearchSnapshotMapper snapshots = mock(ProductSearchSnapshotMapper.class);
        when(snapshots.find(42)).thenReturn(product());
        var index = index(snapshots);
        assertDoesNotThrow(() -> index.indexLatest(42)); // attempted version 3; stored version 4
        assertThrows(IllegalStateException.class, () -> index.indexLatest(42)); // other 409 type
        assertThrows(IllegalStateException.class, () -> index.indexLatest(42)); // stored version is only 3
        assertEquals(2, getDocument.get());
    }

    private ElasticsearchProductIndex index(ProductSearchSnapshotMapper snapshots) {
        return new ElasticsearchProductIndex("http://127.0.0.1:" + server.getAddress().getPort(),
                "", new ObjectMapper(), snapshots);
    }

    private void start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private static ProductEntity product() {
        ProductEntity product = new ProductEntity();
        product.setId(42L);
        product.setVersion(2);
        product.setCategoryId(1L);
        product.setTitle("book");
        product.setDescription("used book");
        product.setStatus("ON_SALE");
        product.setPrice(new BigDecimal("20.00"));
        product.setCreatedAt(LocalDateTime.now());
        return product;
    }
}

package com.campus.campus_trade_backend.product.search;

import com.campus.campus_trade_backend.product.dto.ProductSummaryResponse;
import com.campus.campus_trade_backend.product.service.ProductService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProductSearchControllerTests {
    @Test
    void staleHitsAreSkippedAndNextPageDoesNotRepeatFilledCandidates() {
        FakeIndex index = new FakeIndex();
        FakeProducts products = new FakeProducts();
        var ids = List.of(1L, 2L, 3L, 4L, 5L);
        index.ids = ids;
        // 1 仍在 ES，却已在 MySQL 下架；mapper 返回顺序也不必与 ES 一致。
        products.summaries = List.of(summary(5), summary(4), summary(3), summary(2));
        var controller = new ProductSearchController(index, products, new SimpleMeterRegistry());

        var first = controller.search("books", null, null, null, 1, 2);
        var second = controller.search("books", null, null, null, 2, 2);

        assertEquals(List.of(2L, 3L), first.items().stream().map(ProductSummaryResponse::id).toList());
        assertEquals(List.of(4L, 5L), second.items().stream().map(ProductSummaryResponse::id).toList());
        assertEquals(5, first.total()); // 兼容字段：ES 命中上界，不是当前可售精确数。
        assertEquals(2, products.batchCalls);
    }

    @Test
    void fillsPageFromSecondCandidateBatchWhenFirstHundredAreStale() {
        FakeIndex index = new FakeIndex();
        FakeProducts products = new FakeProducts();
        index.ids = LongStream.rangeClosed(1, 120).boxed().toList();
        products.summaries = LongStream.rangeClosed(101, 120).mapToObj(ProductSearchControllerTests::summary).toList();
        var result = new ProductSearchController(index, products, new SimpleMeterRegistry())
                .search("books", null, null, null, 1, 20);
        assertEquals(20, result.items().size());
        assertEquals(101L, result.items().get(0).id());
        assertEquals(120L, result.items().get(19).id());
        assertEquals(2, index.batchCalls);
        assertEquals(2, products.batchCalls);
    }

    @Test
    void rejectsDeepPaginationAndCapsCandidateScanBatches() {
        FakeIndex index = new FakeIndex();
        FakeProducts products = new FakeProducts();
        var controller = new ProductSearchController(index, products, new SimpleMeterRegistry());

        ResponseStatusException deep = assertThrows(ResponseStatusException.class,
                () -> controller.search("books", null, null, null, 21, 50));
        assertEquals(HttpStatus.BAD_REQUEST, deep.getStatusCode());

        index.ids = LongStream.rangeClosed(1, 2000).boxed().toList();
        products.summaries = List.of();
        var empty = controller.search("books", null, null, null, 1, 20);
        assertEquals(0, empty.items().size());
        assertEquals(10, index.batchCalls);
        assertEquals(10, products.batchCalls);
    }

    private static ProductSummaryResponse summary(long id) {
        return new ProductSummaryResponse(id, 1L, "教材", "书", BigDecimal.ONE,
                "GOOD", "卖家", null, LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private static class FakeIndex extends ElasticsearchProductIndex {
        List<Long> ids;
        int batchCalls;
        FakeIndex() { super("http://localhost:1", "", new ObjectMapper(), null); }
        @Override public SearchPage searchCandidates(String keyword, Long categoryId, BigDecimal minPrice,
                                                     BigDecimal maxPrice, int from, int size) {
            assertEquals("books", keyword);
            batchCalls++;
            return new SearchPage(ids.subList(from, Math.min(from + size, ids.size())), ids.size());
        }
    }

    private static class FakeProducts extends ProductService {
        List<ProductSummaryResponse> summaries;
        int batchCalls;
        FakeProducts() { super(null, null, null, null, null); }
        @Override public List<ProductSummaryResponse> findOnSaleSummariesByIds(List<Long> ids) {
            batchCalls++;
            return summaries;
        }
    }
}

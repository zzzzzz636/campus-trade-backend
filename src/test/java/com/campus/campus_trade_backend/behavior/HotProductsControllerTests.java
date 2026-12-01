package com.campus.campus_trade_backend.behavior;

import com.campus.campus_trade_backend.product.entity.ProductEntity;
import com.campus.campus_trade_backend.product.mapper.ProductMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class HotProductsControllerTests {
    private final BehaviorRedisStore store = mock(BehaviorRedisStore.class);
    private final ProductMapper products = mock(ProductMapper.class);
    private final HotProductsController controller = new HotProductsController(store, products);

    @Test
    void keepsRedisRankWithOneMysqlBatchEvenWhenSqlReturnsDifferentOrder() {
        when(store.top(anyInt(), any(Instant.class))).thenReturn(List.of(
                new BehaviorRedisStore.HotProduct(1, 9),
                new BehaviorRedisStore.HotProduct(2, 8),
                new BehaviorRedisStore.HotProduct(3, 7)));
        when(products.findOnSaleSummariesByIds(List.of(1L, 2L, 3L)))
                .thenReturn(List.of(product(3, "第三"), product(1, "第一"), product(2, "第二")));

        var result = controller.list(2);
        assertEquals(List.of(1L, 2L), result.stream().map(HotProductsController.HotProductResponse::productId).toList());
        assertEquals(List.of(9L, 8L), result.stream().map(HotProductsController.HotProductResponse::score).toList());
        verify(products, times(1)).findOnSaleSummariesByIds(List.of(1L, 2L, 3L));
        verify(products, never()).findOnSaleById(anyLong());
    }

    @Test
    void filtersMissingOrNoLongerOnSaleProductsWithoutChangingRemainingRank() {
        when(store.top(anyInt(), any(Instant.class))).thenReturn(List.of(
                new BehaviorRedisStore.HotProduct(1, 9),
                new BehaviorRedisStore.HotProduct(2, 8),
                new BehaviorRedisStore.HotProduct(3, 7)));
        when(products.findOnSaleSummariesByIds(List.of(1L, 2L, 3L)))
                .thenReturn(List.of(product(3, "第三"), product(1, "第一")));
        assertEquals(List.of(1L, 3L), controller.list(3).stream()
                .map(HotProductsController.HotProductResponse::productId).toList());
        verify(products, times(1)).findOnSaleSummariesByIds(any());
    }

    @Test
    void emptyRankDoesNotQueryMysql() {
        when(store.top(anyInt(), any(Instant.class))).thenReturn(List.of());
        assertEquals(List.of(), controller.list(10));
        verifyNoInteractions(products);
    }

    private static ProductEntity product(long id, String title) {
        ProductEntity product = new ProductEntity();
        product.setId(id);
        product.setTitle(title);
        return product;
    }
}

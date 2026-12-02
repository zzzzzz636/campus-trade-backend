package com.campus.campus_trade_backend.product.search;

import com.campus.campus_trade_backend.product.dto.ProductSummaryResponse;
import com.campus.campus_trade_backend.product.dto.ProductsPageResponse;
import com.campus.campus_trade_backend.product.service.ProductService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/products/search")
@ConditionalOnProperty(name = "campus.search.enabled", havingValue = "true")
public class ProductSearchController {
    private static final int CANDIDATE_BATCH = 100;
    private static final int MAX_CANDIDATES = 1000;
    private static final int MAX_BATCHES = 10;
    private final ElasticsearchProductIndex index;
    private final ProductService products;
    private final MeterRegistry metrics;

    public ProductSearchController(ElasticsearchProductIndex index, ProductService products, MeterRegistry metrics) {
        this.index = index;
        this.products = products;
        this.metrics = metrics;
    }

    @GetMapping
    public ProductsPageResponse search(@RequestParam(defaultValue = "") String q,
                                       @RequestParam(required = false) Long categoryId,
                                       @RequestParam(required = false) @DecimalMin("0.00") BigDecimal minPrice,
                                       @RequestParam(required = false) @DecimalMin("0.00") BigDecimal maxPrice,
                                       @RequestParam(defaultValue = "1") @Min(1) @Max(100) int page,
                                       @RequestParam(defaultValue = "10") @Min(1) @Max(50) int size) {
        if (q.length() > 100 || categoryId != null && categoryId < 1
                || minPrice != null && minPrice.signum() < 0 || maxPrice != null && maxPrice.signum() < 0
                || minPrice != null && maxPrice != null && minPrice.compareTo(maxPrice) > 0
                || page < 1 || page > 100 || size < 1 || size > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "搜索条件不合法");
        }
        if ((long) page * size > MAX_CANDIDATES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "搜索分页过深，请缩小关键词或筛选条件");
        }
        long esTotal = 0;
        int from = 0;
        int batches = 0;
        int validSeen = 0;
        int firstWanted = (page - 1) * size;
        List<ProductSummaryResponse> items = new ArrayList<>(size);
        Set<Long> seenIds = new HashSet<>();
        // 从第一页扫描并数 MySQL 当前可见商品；否则前页补齐会与后页重复。同时限制最大扫描批数避免深分页放大。
        while (from < MAX_CANDIDATES && batches < MAX_BATCHES && validSeen < firstWanted + size) {
            batches++;
            int batchSize = Math.min(CANDIDATE_BATCH, MAX_CANDIDATES - from);
            Timer.Sample sample = Timer.start(metrics);
            ElasticsearchProductIndex.SearchPage found;
            try {
                found = index.searchCandidates(q.trim(), categoryId, minPrice, maxPrice, from, batchSize);
                sample.stop(metrics.timer("campus.search.index.latency", "result", "success"));
            } catch (IllegalStateException unavailable) {
                sample.stop(metrics.timer("campus.search.index.latency", "result", "failure"));
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "搜索服务暂不可用，请使用普通商品列表", unavailable);
            }
            esTotal = found.total();
            if (found.productIds().isEmpty()) break;
            Map<Long, ProductSummaryResponse> current = new HashMap<>();
            for (ProductSummaryResponse product : products.findOnSaleSummariesByIds(found.productIds())) {
                current.put(product.id(), product);
            }
            for (Long id : found.productIds()) {
                if (!seenIds.add(id)) continue;
                ProductSummaryResponse product = current.get(id);
                if (product == null) continue;
                // 索引可能仍保留修改前的价格/分类；只有符合最新结构化条件的商品才计入分页。
                if (categoryId != null && !categoryId.equals(product.categoryId())
                        || minPrice != null && product.price().compareTo(minPrice) < 0
                        || maxPrice != null && product.price().compareTo(maxPrice) > 0) continue;
                if (validSeen++ >= firstWanted && items.size() < size) items.add(product);
            }
            from += found.productIds().size();
            if (from >= esTotal) break;
        }
        // total 保持兼容，表示 ES 命中数上界，不是 MySQL 校验后的精确可售总数。
        return new ProductsPageResponse(items, page, size, esTotal);
    }
}

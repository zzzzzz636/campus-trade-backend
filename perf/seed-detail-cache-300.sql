-- Run only in the isolated 10,000-product performance database, after Flyway and seed-search-10000.sql.
-- Adds three synthetic sellers and two real tiny PNG files per selected product.
-- The matching files are generated under target/perf-uploads by the cache benchmark setup.
SET NAMES utf8mb4;

INSERT INTO app_user (email, password_hash, nickname, status, created_at)
VALUES ('cache-perf-b@example.invalid', 'synthetic-no-login', '二手教材卖家乙', 'ACTIVE', CURRENT_TIMESTAMP),
       ('cache-perf-c@example.invalid', 'synthetic-no-login', '宿舍闲置卖家丙', 'ACTIVE', CURRENT_TIMESTAMP)
ON DUPLICATE KEY UPDATE id = id;

UPDATE product p JOIN app_user u ON u.email = 'cache-perf-b@example.invalid'
SET p.seller_id = u.id, p.version = p.version + 1
WHERE p.id BETWEEN 1101 AND 1200;
UPDATE product p JOIN app_user u ON u.email = 'cache-perf-c@example.invalid'
SET p.seller_id = u.id, p.version = p.version + 1
WHERE p.id BETWEEN 1201 AND 1300;

INSERT INTO product_image (product_id, storage_key, original_name, content_type, file_size, sort_order, created_at)
SELECT p.id, CONCAT('cache-perf-', p.id, '-', slot.sort_order, '.png'),
       CONCAT('campus-item-', slot.sort_order, '.png'), 'image/png', 68, slot.sort_order, CURRENT_TIMESTAMP
FROM product p
CROSS JOIN (SELECT 0 AS sort_order UNION ALL SELECT 1) slot
WHERE p.id BETWEEN 1001 AND 1300 AND p.status = 'ON_SALE'
  AND NOT EXISTS (SELECT 1 FROM product_image pi WHERE pi.product_id = p.id);

SELECT COUNT(*) AS selected_products FROM product WHERE id BETWEEN 1001 AND 1300 AND status = 'ON_SALE';
SELECT COUNT(*) AS selected_images FROM product_image WHERE product_id BETWEEN 1001 AND 1300;
SELECT COUNT(DISTINCT seller_id) AS selected_sellers FROM product WHERE id BETWEEN 1001 AND 1300;

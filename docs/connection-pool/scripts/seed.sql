-- 회원 1명당 장바구니 1개, 상품 1개. 회원마다 주문을 한 번만 만들 수 있어서(결제 대기 주문 1건 제한) 넉넉히 넣는다.
SET SESSION cte_max_recursion_depth = 100000;
INSERT INTO market_members (id, email, name, role, state, created_at, updated_at)
WITH RECURSIVE s(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM s WHERE n < 60000)
SELECT n, CONCAT('bench-', n, '@test.local'), 'bench', 'USER', 'ACTIVE', NOW(), NOW() FROM s;
INSERT INTO market_carts (id, buyer_id, items_count, created_at, updated_at)
SELECT id, id, 1, NOW(), NOW() FROM market_members;
INSERT INTO market_cart_items (id, cart_id, product_id, quantity, created_at, updated_at)
SELECT id, id, 1, 1, NOW(), NOW() FROM market_carts;
ANALYZE TABLE market_members, market_carts, market_cart_items;

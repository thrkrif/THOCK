-- 주문 Saga 불변식. 위반 건수가 모두 0이어야 한다.
-- 시나리오마다 회원 ID와 상품 ID를 같은 구간(@from ~ @to)에서 쓰므로 그 구간만 센다.
-- saga_pg.ledger는 가짜 PG가 실제로 승인하고 취소한 금액이다. 우리 DB가 아니라 이 장부를 기준으로 돈을 확인한다.
-- @balance는 주문하기 전의 예치금이다. 회원마다 주문이 하나뿐이므로 예치금의 증감은 모두 그 주문에서 생긴 것이다.
WITH items AS (
    SELECT order_id, SUM(IF(state IN ('CANCELLED', 'REFUNDED'), total_sale_price, 0)) AS canceled_price
    FROM saga_market.market_order_items GROUP BY order_id
), orders AS (
    SELECT o.order_number, o.state,
           -- 재고 확인은 1분, 결제는 15분 안에 끝나야 한다
           IF(o.state = 'PENDING_STOCK', o.created_at + INTERVAL 1 MINUTE, o.request_payment_date + INTERVAL 15 MINUTE) AS deadline,
           o.state IN ('CANCELLED', 'REFUNDED') AS canceled,
           o.state IN ('PENDING_STOCK', 'PENDING_PAYMENT') AS pending,
           COALESCE(l.approved, 0) AS approved,
           COALESCE(l.canceled, 0) AS refunded,
           CAST(w.balance AS SIGNED) - @balance AS wallet_change,
           -- 취소하지 않은 상품의 값. 쿠폰을 쓴 주문은 상품값의 합보다 적게 냈으므로 0보다 작아질 수 있다
           IF(o.state IN ('CANCELLED', 'REFUNDED'), 0, GREATEST(CAST(o.total_sale_price AS SIGNED) - i.canceled_price, 0)) AS price
    FROM saga_market.market_orders o
    JOIN items i ON i.order_id = o.id
    JOIN saga_payment.payment_wallets w ON w.holder_id = o.buyer_id
    LEFT JOIN saga_pg.ledger l ON l.order_number = o.order_number
    WHERE o.buyer_id BETWEEN @from AND @to
), money AS (
    -- paid는 돌려받은 돈을 빼고 지금까지 낸 돈이다
    SELECT *, approved - refunded - wallet_change AS paid FROM orders
), stock AS (
    SELECT p.id, p.reserved_stock,
           COALESCE(SUM(IF(i.state IN ('PAYMENT_COMPLETED', 'PREPARING', 'SHIPPING', 'DELIVERED'), i.quantity, 0)), 0) AS paid,
           COALESCE(SUM(IF(o.state IN ('PENDING_STOCK', 'PENDING_PAYMENT'), i.quantity, 0)), 0) AS pending
    FROM saga_product.products p
    LEFT JOIN saga_market.market_order_items i ON i.product_id = p.id
    LEFT JOIN saga_market.market_orders o ON o.id = i.order_id
    WHERE p.id BETWEEN @from AND @to
    GROUP BY p.id, p.reserved_stock
)
SELECT '결제됐는데 재고가 없음', COALESCE(SUM(GREATEST(paid - reserved_stock, 0)), 0) FROM stock
UNION ALL
SELECT '취소됐는데 재고를 붙잡고 있음', COALESCE(SUM(GREATEST(reserved_stock - paid - pending, 0)), 0) FROM stock
UNION ALL
SELECT '취소됐는데 쿠폰이 사용된 상태', COUNT(*)
FROM saga_market.market_member_coupons c JOIN orders o ON o.order_number = c.used_order_number
WHERE o.canceled AND c.status = 'USED'
UNION ALL
SELECT '취소됐는데 돈을 돌려받지 못함', COUNT(*) FROM money WHERE NOT pending AND paid > price
UNION ALL
SELECT '낸 돈보다 많이 돌려받음', COUNT(*) FROM money WHERE NOT pending AND paid < price
UNION ALL
SELECT '카드로 낸 돈을 예치금으로 돌려받음', COUNT(*) FROM money WHERE NOT pending AND paid = price AND wallet_change > 0
UNION ALL
SELECT '카드는 취소됐는데 주문은 환불 중', COUNT(*) FROM orders WHERE state IN ('CANCELLED', 'PARTIALLY_CANCELLED') AND refunded > 0
UNION ALL
SELECT '돈을 냈는데 주문은 결제 대기', COUNT(*) FROM orders WHERE pending AND approved > refunded
UNION ALL
SELECT '기한이 지났는데 끝나지 않은 주문', COUNT(*) FROM orders
WHERE pending AND deadline < NOW() - INTERVAL 5 MINUTE
UNION ALL
-- 토스는 인증 후 10분이 지나면 승인하지 않으므로 그 전에 완료되거나 되돌려져야 한다
SELECT '15분 넘게 확인 중인 결제', COUNT(*) FROM saga_payment.payment_payments
WHERE buyer_id BETWEEN @from AND @to AND status = 'PG_PENDING' AND updated_at < NOW() - INTERVAL 15 MINUTE;

-- 재고 예약 기록은 3단계에서 생겼다. 그 전의 코드로도 잴 수 있게, 테이블이 있을 때만 예약 재고와 비교한다.
SET @compare_reservations = IF(
    EXISTS(SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'saga_product' AND TABLE_NAME = 'product_stock_reservations'),
    "SELECT '예약 재고가 예약 기록의 합계와 다름', COUNT(*) FROM (
         SELECT p.reserved_stock, COALESCE(SUM(IF(r.status = 'RESERVED', r.quantity, 0)), 0) AS recorded
         FROM saga_product.products p LEFT JOIN saga_product.product_stock_reservations r ON r.product_id = p.id
         WHERE p.id BETWEEN @from AND @to GROUP BY p.id, p.reserved_stock) s
     WHERE reserved_stock <> recorded",
    'DO 0');
PREPARE compare_reservations FROM @compare_reservations;
EXECUTE compare_reservations;

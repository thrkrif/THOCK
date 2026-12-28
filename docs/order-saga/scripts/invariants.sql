-- 주문 Saga 불변식. 위반 건수가 모두 0이어야 한다.
-- 시나리오마다 회원 ID와 상품 ID를 같은 구간(@from ~ @to)에서 쓰므로 그 구간만 센다.
-- saga_pg.ledger는 가짜 PG가 실제로 승인하고 취소한 금액이다. 우리 DB가 아니라 이 장부를 기준으로 돈을 확인한다.
WITH orders AS (
    SELECT o.order_number, o.buyer_id, o.state, o.request_payment_date,
           o.state IN ('CANCELLED', 'REFUNDED') AS canceled,
           o.state IN ('PENDING_STOCK', 'PENDING_PAYMENT') AS pending,
           COALESCE(l.approved, 0) AS approved,
           COALESCE(l.canceled, 0) AS refunded
    FROM saga_market.market_orders o
    LEFT JOIN saga_pg.ledger l ON l.order_number = o.order_number
    WHERE o.buyer_id BETWEEN @from AND @to
), stock AS (
    SELECT p.id, p.reserved_stock,
           COALESCE(SUM(IF(o.state = 'PAYMENT_COMPLETED', i.quantity, 0)), 0) AS paid,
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
SELECT '취소됐는데 돈을 돌려받지 못함', COUNT(*) FROM orders WHERE canceled AND approved > refunded
UNION ALL
SELECT '낸 돈보다 많이 돌려받음', COUNT(*)
FROM orders o JOIN saga_payment.payment_wallets w ON w.holder_id = o.buyer_id
WHERE o.refunded + w.balance > o.approved
UNION ALL
SELECT '돈을 냈는데 주문은 결제 대기', COUNT(*) FROM orders WHERE pending AND approved > refunded
UNION ALL
SELECT '결제 기한이 지났는데 결제 대기', COUNT(*) FROM orders
WHERE pending AND request_payment_date < NOW() - INTERVAL 35 MINUTE
UNION ALL
-- 토스는 인증 후 10분이 지나면 승인하지 않으므로 그 전에 완료되거나 되돌려져야 한다
SELECT '15분 넘게 확인 중인 결제', COUNT(*) FROM saga_payment.payment_payments
WHERE buyer_id BETWEEN @from AND @to AND status = 'PG_PENDING' AND updated_at < NOW() - INTERVAL 15 MINUTE;

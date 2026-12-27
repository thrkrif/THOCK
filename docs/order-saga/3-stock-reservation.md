# 3단계: 주문별 재고 예약

이슈: #54 / 측정한 코드: product `e7e8b19` + market·payment `eb2ee3f` / 측정일: 2026-12-28

## 한 줄 요약

상품마다 예약 수량의 합계만 있어서 누가 예약했는지 알 수 없었다. 이제 **주문별로 예약을 기록하고**, 해제와 구매 확정은 그 기록이 있을 때만 한 번 반영한다. 결제 전에 재고를 예약하는 API도 만들었다. market이 이 API를 쓰는 것은 [4단계](4-order-saga.md)부터다.

## 1. 바꾼 방법

`product_stock_reservations`에 주문 번호, 상품, 수량, 상태를 저장한다. 주문 번호와 상품의 조합은 하나뿐이다.

| 요청 | 기록 없음 | `RESERVED` | `RELEASED` | `COMMITTED` |
|---|---|---|---|---|
| 예약 (API) | 모두 가능하면 예약 | 이미 예약했다고 답함 | 취소된 주문이라 거절 | 이미 예약했다고 답함 |
| 해제 (이벤트) | `RELEASED`로 기록 | 재고를 풀고 `RELEASED` | 무시 | 무시 |
| 구매 확정 (이벤트) | 오류, DLQ | 재고를 빼고 `COMMITTED` | 오류, DLQ | 무시 |

- **예약하지 않은 주문을 해제하면 다른 주문의 예약이 풀리던 문제**(2번)가 없어졌다. 자기 기록이 있을 때만 푼다
- **해제가 예약보다 먼저 도착해도 된다.** 해제할 것이 없으면 `RELEASED`로 남겨, 늦게 도착한 예약이 취소된 주문의 재고를 잡지 못하게 한다
- **예약은 모두 하거나 하나도 하지 않는다.** 부족하면 200 응답에 부족한 상품을 담는다. market은 "답을 받지 못했다"만 예외로 처리하면 된다
- **market에 알려 주는 재고에서 예약분을 뺀다**(1번). 판매자가 수정할 때 쓰는 상품 상세의 재고는 총재고 그대로다
- 상품을 ID 순서로 먼저 잠그고 기록을 읽는다. 같은 주문의 예약과 해제가 겹쳐도 하나씩 처리되고, 서로 다른 주문이 교착 상태에 빠지지 않는다

## 2. 확인한 것

- 예약, 해제, 확정이 겹치거나 순서가 바뀌는 테스트 11건이 H2와 실제 MySQL 8.0에서 모두 통과한다. 0단계에서 꺼 둔 재현 테스트 2건(1, 2번)도 켰다
- 이전 market이 결제 뒤에 보내는 `RESERVE` 이벤트도 같은 기록을 남긴다. 새 product에 이전 market을 붙여 0~1단계의 시나리오를 돌린 결과가 [1단계](1-payment-refund.md)와 같았다. 원본은 [results/](results)의 `3-stock-reservation-*`이다

재고 1개를 10명이 주문하면 여전히 9명은 재고 없이 결제한다. 예약을 결제 앞으로 옮기는 4단계에서 고친다.

## 3. 배포할 때

이미 예약된 재고에는 기록이 없어서, 그대로 배포하면 해제와 구매 확정이 무시된다. 그래서 기존 예약을 기록으로 채운다. 이벤트가 오가는 중에 채우면 기록이 어긋나므로 4단계와 함께, 요청을 잠시 막고 배포한다. 전체 순서는 [4단계 문서](4-order-saga.md#6-배포할-때)에 있다.

```sql
-- product를 멈춘 뒤, V9__add_stock_reservations.sql의 CREATE TABLE을 먼저 실행하고 이어서 실행한다.
-- market 테이블이 다른 서버에 있으면 SELECT 결과를 옮겨 넣는다
INSERT INTO product_stock_reservations (order_number, product_id, quantity, status, created_at, updated_at)
SELECT o.order_number, i.product_id, SUM(i.quantity), 'RESERVED', NOW(6), NOW(6)
FROM market_order_items i
JOIN market_orders o ON o.id = i.order_id
WHERE o.payment_date IS NOT NULL
  AND i.state IN ('PAYMENT_COMPLETED', 'PREPARING', 'SHIPPING', 'DELIVERED', 'CANCELLED') -- CANCELLED는 환불을 기다리는 상품
GROUP BY o.order_number, i.product_id;

-- 결과가 없어야 한다. 있으면 재고 없이 결제된 주문(1번)이 섞인 것이므로, DLQ에서 주문을 찾아 환불하고 그 주문의 기록을 지운다
SELECT p.id, p.reserved_stock, COALESCE(SUM(r.quantity), 0) AS recorded
FROM products p LEFT JOIN product_stock_reservations r ON r.product_id = p.id AND r.status = 'RESERVED'
GROUP BY p.id, p.reserved_stock HAVING p.reserved_stock <> recorded;
```

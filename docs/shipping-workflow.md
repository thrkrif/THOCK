# 배송 워크플로우

배송은 주문 단위가 아니라 **주문상품 단위**다. 한 주문에 여러 판매자의 상품이 섞일 수 있어서, 판매자마다 자기 상품의 송장을 따로 등록한다.

| 순서 | 누가 | 하는 일 | API | 주문상품 상태 | 배송 상태 |
|---|---|---|---|---|---|
| 1 | 구매자 | 결제 완료 | | `PAYMENT_COMPLETED` | 없음 |
| 2 | 판매자 | 발송할 상품 확인 | `GET /api/v1/shipments/pending` | | |
| 3 | 판매자 | 송장 등록 | `POST /api/v1/shipments` | `PREPARING` | `PREPARING` |
| 4 | 판매자 | 출고 | `PATCH /api/v1/shipments/{id}/status` | `SHIPPING` | `SHIPPED` |
| 5 | 판매자 | 배송 중 | 위와 같음 | `SHIPPING` | `IN_TRANSIT` |
| 6 | 판매자 | 배송 완료 | 위와 같음 | `DELIVERED` | `DELIVERED` |
| 7 | 스케줄러 | 배송 완료 7일 뒤 자동 구매 확정, 정산 | | `CONFIRMED` | |

- 배송 상태는 판매자가 직접 바꾼다. 택배사 API와 연결되어 있지 않다.
- 관리자는 모든 판매자의 상품을 볼 수 있고 처리할 수 있다.
- 구매자는 배송 목록을 볼 수 없다(403). 택배사와 송장번호는 주문 상세(`GET /api/v1/orders/{orderId}`)에서 본다.

## 발송할 상품 목록 (`GET /api/v1/shipments/pending`)

송장을 등록하려면 주문상품 ID가 필요한데, 판매자가 그 ID를 볼 방법이 없어서 추가했다.

- 조건은 주문상품 상태가 `PAYMENT_COMPLETED`인 것이다. 송장을 등록하면 `PREPARING`, 취소하면 `CANCELLED`로 바뀌므로 저절로 목록에서 빠진다.
- 먼저 주문한 상품이 먼저 나온다.
- 송장을 쓰는 데 필요한 받는 사람과 주소까지만 담는다. 전화번호는 주문에서 받지 않아 없다.
- 새 인덱스는 만들지 않았다. 주문상품 10만 건에서 `EXPLAIN`으로 확인했고, 둘 다 filesort가 없다.
  - 판매자: `idx_seller_state (seller_id, state)`
  - 관리자: `idx_order_items_state_delivered (state, delivered_at)`. `delivered_at is null` 조건을 함께 적어야 id 순서대로 읽는다.
- 목록을 보는 사이 구매자가 취소하면 송장 등록은 `SHIPPING-400-2`로 실패한다.

## 일부만 취소한 주문

취소한 상품만 환불하고, 나머지 상품은 배송과 구매 확정을 그대로 이어 간다. 아직 발송하지 않은 상품은 나중에 더 취소할 수 있다.

| 상황 | 주문 상태 | 상품 상태 |
|---|---|---|
| A를 취소하고 환불을 기다림 | `PARTIALLY_CANCELLED` | A `CANCELLED`, B `PAYMENT_COMPLETED` |
| A의 환불이 끝남 | `PARTIALLY_REFUNDED` | A `REFUNDED`, B는 그대로 |
| B를 배송하고 구매 확정함 | `PARTIALLY_REFUNDED` | A `REFUNDED`, B `SHIPPING` → `DELIVERED` → `CONFIRMED` |
| B도 취소함 | `CANCELLED` (쿠폰 복원) → `REFUNDED` | 모두 `REFUNDED` |

- 주문은 `PARTIALLY_REFUNDED`로 남으므로 배송이 어디까지 왔는지는 상품 상태로 본다.
- 한 주문에서 환불이 여러 번 일어난다. 환불 완료 이벤트는 금액이 아니라 `refundId`로 구분한다. 금액으로 구분하면 값이 같은 상품의 두 번째 환불이 중복으로 버려진다.
- 정산과 재고 이벤트는 이번에 환불된 상품만 보낸다.
- 상품만 바뀌고 주문 상태가 그대로여도 주문의 `version`을 올린다(`Order.updateStateFromItems()`). 올리지 않으면 같은 상품의 취소와 구매 확정이 겹쳤을 때 환불과 정산이 둘 다 된다. 겹치면 늦은 쪽은 409를 받는다.
- 환불 완료 이벤트는 어느 상품의 환불인지 담지 않는다. 연달아 취소하면 첫 환불이 끝날 때 취소한 상품이 모두 환불 완료로 보인다. 나머지 금액은 payment가 이어서 환불한다.

2027-01-02 이전에는 환불이 끝날 때 나머지 상품을 바로 구매 확정했다([#62](https://github.com/thrkrif/THOCK/issues/62)). 그래서 보내지 않은 상품이 정산되고 송장도 등록할 수 없었다.

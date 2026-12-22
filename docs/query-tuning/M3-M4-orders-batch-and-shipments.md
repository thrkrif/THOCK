# M3. 자동 구매 확정 배치 / M4. 판매자 배송 목록

## M3. 자동 구매 확정 배치 — (state, delivered_at) 인덱스

### 증상과 원인

매일 새벽 3시 `OrderAutoConfirmScheduler` 가 배송 완료 후 7일 지난 주문상품을 찾는다.

```sql
EXPLAIN SELECT ... FROM market_order_items oi1_0
WHERE oi1_0.state = 'DELIVERED' AND oi1_0.delivered_at < now() - INTERVAL 7 DAY;
```

| type | key | rows | Extra |
|---|---|---|---|
| ALL | NULL | 1,190,732 | Using where |

기존 인덱스 `idx_seller_state (seller_id, state)` 는 **선두 컬럼이 `seller_id`** 라 `seller_id` 조건이 없는 이 쿼리에 쓸 수 없다.
복합 인덱스는 앞 컬럼부터 순서대로만 쓸 수 있다(왼쪽 접두어 규칙).

### 해결 (Flyway `market V5`)

```sql
CREATE INDEX idx_order_items_state_delivered ON market_order_items (state, delivered_at);
```

### 결과

| | 전 | 후 |
|---|---|---|
| 서버 실행 시간 | 379ms | 163ms |
| 계획 | `ALL`, 119만 행 | `range` (`state = 'DELIVERED' AND delivered_at < ?`), 7만 행 |

이 측정은 대상이 7만 건(테스트 데이터에 쌓인 2주치)이라 행을 읽어 오는 시간이 대부분이다.
배치가 매일 돌면 평상시 대상은 하루치뿐이라 차이가 더 커진다(H1 정리 스케줄러와 같은 구조).

## M4. 판매자·관리자 배송 목록 `GET /api/v1/shipments/me` — 인덱스 + fetch join + 페이징

### 증상

```
# Query_time: 1.362751  Rows_sent: 2758  Rows_examined: 944039  Read_rnd_next: 941282  Sort_rows: 2758
select s1_0.id, ... from market_shipments s1_0 where s1_0.seller_id=100 order by s1_0.created_at desc;
```

그리고 Prometheus 지표 `market_http_db_select_queries` 로 보니 **요청 1번에 SELECT 가 57번** 나갔다(41요청 / 2,337 SELECT).

### 원인 1: 인덱스 없음

```sql
EXPLAIN SELECT ... FROM market_shipments s1_0 WHERE s1_0.seller_id = 100 ORDER BY s1_0.created_at DESC;

-- 2단계: 페이지 조회 (Hibernate 가 만드는 SQL 과 같은 모양)
EXPLAIN SELECT s.*, oi.*, o.* FROM market_shipments s JOIN market_order_items oi ON oi.id = s.order_item_id
  JOIN market_orders o ON o.id = oi.order_id WHERE s.seller_id = 4 ORDER BY s.created_at DESC, s.id DESC LIMIT 0, 10;
EXPLAIN SELECT s.*, oi.*, o.* FROM market_shipments s JOIN market_order_items oi ON oi.id = s.order_item_id
  JOIN market_orders o ON o.id = oi.order_id ORDER BY s.created_at DESC, s.id DESC LIMIT 0, 10;   -- 관리자
SELECT count(s.id) FROM market_shipments s;   -- 관리자 count
```

| type | key | rows | Extra |
|---|---|---|---|
| ALL | NULL | 933,759 | Using where; Using filesort |

### 원인 2: 응답 변환 중 지연 로딩

```java
public static ShipmentResponse from(Shipment shipment) {
    var item = shipment.getOrderItem();   // LAZY → 조회
    var order = item.getOrder();          // LAZY → 조회
```

`default_batch_fetch_size: 100` 덕분에 1건씩(N+1)은 아니지만, 배송 2,758건이면 주문상품 28번 + 주문 28번이 추가로 나간다.
구매자용 조회(`findByBuyerId`)는 이미 `join fetch` 였는데 판매자용만 빠져 있었다.

### 해결

```sql
-- Flyway market V6
CREATE INDEX idx_shipments_seller_created ON market_shipments (seller_id, created_at);
```

```java
// ShipmentRepository: 메서드 이름 기반 쿼리 → fetch join
@Query("select s from Shipment s join fetch s.orderItem oi join fetch oi.order o where s.sellerId = :sellerId order by s.createdAt desc")
List<Shipment> findBySellerIdOrderByCreatedAtDesc(@Param("sellerId") Long sellerId);
```

### 결과

| | 전 | 후 |
|---|---|---|
| 배송 조회 쿼리 (조인 포함) | 298ms (`ALL` + filesort) | 72ms (`ref`, Backward index scan, PK 조인) |
| 요청당 SELECT 수 | 57 | **1** |
| API p95 (k6) | 955ms | **216ms** |

```
-> Nested loop inner join  (actual time=14.9..248 rows=2758 loops=1)
    -> Nested loop inner join
        -> Index lookup on s1_0 using idx_shipments_seller_created (seller_id=100) (reverse)  (rows=2758)
        -> Single-row index lookup on oi1_0 using PRIMARY (id=s1_0.order_item_id)  (loops=2758)
    -> Single-row index lookup on o1_0 using PRIMARY (id=oi1_0.order_id)  (loops=2758)
```

### 2단계: 페이징 + 관리자용 `(created_at)` 인덱스

위 작업 뒤에도 배송 목록은 전체를 한 번에 내려줬다. 판매자 4번은 5.4만 건(응답 17.9MB), 관리자는 94만 건 전체였다.
처음에는 응답 형식이 바뀌어 보류했다가, M2 와 같은 방식으로 페이징을 넣었다.

**바꾼 것**

```java
// fetch join 은 그대로 두고 Page 로 받는다. count 쿼리에는 fetch join 을 쓸 수 없어 따로 적는다
@Query(value = "select s from Shipment s join fetch s.orderItem oi join fetch oi.order o where s.sellerId = :sellerId",
        countQuery = "select count(s) from Shipment s where s.sellerId = :sellerId")
Page<Shipment> findBySellerId(@Param("sellerId") Long sellerId, Pageable pageable);

@Query(value = "select s from Shipment s join fetch s.orderItem oi join fetch oi.order o",
        countQuery = "select count(s) from Shipment s")
Page<Shipment> findAllWithOrder(Pageable pageable);   // 관리자
```

```sql
-- Flyway market V8: 관리자 목록(전체 배송 최신순)
CREATE INDEX idx_shipments_created ON market_shipments (created_at);
```

- **M2 와 달리 fetch join 을 그대로 둘 수 있다.** M2 의 주문상품은 주문 1건에 여러 건인 컬렉션이라 fetch join 하면 행이 늘어
  DB 에서 `LIMIT` 을 걸 수 없었다. 배송 → 주문상품 → 주문은 배송 1건당 1건씩이라 조인해도 행이 늘지 않는다.
  그래서 SQL 에 그대로 `LIMIT` 이 붙고, 요청당 쿼리는 목록 1 + count 1 이다(`ShipmentRepositoryPagingTest`)
- 정렬과 크기 제한은 M2 와 같다. `createdAt` 최신순/오래된순만 허용하고(`id` 를 같은 방향으로 덧붙임), `size` 는 최대 50, 기본 10이다.
  M2 의 `OrderPageables` 를 `CreatedAtPageables` 로 이름을 바꿔 같이 쓴다
- `GET /api/v1/shipments/me` 하나가 관리자, 판매자, 구매자를 모두 처리해서 구매자 응답도 `Page` 로 바뀌었다(구매자용은 3단계에서 없앴다)
- 관리자 목록은 조건 없이 `created_at` 순으로 읽는다. 인덱스가 없으면 94만 건을 정렬한 뒤 10건만 남겼다(584ms)

**측정 (쿼리)**: 21번 실행, 첫 실행 제외 중앙값. 로컬 Docker MySQL, market_shipments 94만 건.

| 쿼리 | 판매자 100 (2,758건) | 판매자 4 (54,588건) | 관리자 (941,281건) |
|---|---|---|---|
| 전: 전체 조회 (판매자는 fetch join 포함) | 60.79ms | 1,538.73ms | 1,150.98ms (배송만) |
| 후: 첫 페이지 최신순 | **0.34ms** | **0.39ms** | 584.45ms → V8 인덱스 후 **0.27ms** |
| 후: 첫 페이지 오래된순 | – | 0.44ms | 0.19ms |
| 후: count | 0.33ms | 4.80ms | 73.32ms |
| 후: 501번째 페이지 (offset 5000) | – | 102.95ms | 97.78ms |

관리자 전 쿼리는 배송만 읽은 시간이다. 실제로는 응답을 만들면서 주문상품·주문을 100건씩 지연 로딩해 약 1.9만 번 추가 조회가 나갔다.

**측정 (API)**: market-service 를 로컬 DB 에 붙여 직접 호출했다. 바꾼 뒤는 10번 중앙값, 바꾸기 전은 워밍업 뒤 2~3번 값이다.

| | 전 | 후 (첫 페이지 10건) |
|---|---|---|
| 판매자 100 | 160~230ms, 응답 906KB | **12ms**, 4KB |
| 판매자 4 | 2.3~2.6초, 응답 17.9MB | **16ms**, 4KB |
| 관리자 | 180초 안에 응답 없음 | **88ms** (대부분 count 73ms) |

**실행 계획**

| 쿼리 | type | key | Extra |
|---|---|---|---|
| 판매자 첫 페이지 | ref | idx_shipments_seller_created | Backward index scan |
| 관리자 첫 페이지, 인덱스 없음 | ALL | NULL | Using filesort |
| 관리자 첫 페이지, V8 후 | index | idx_shipments_created | Backward index scan (rows=10) |
| 관리자 count | index | uk_market_shipment_order_item | Using index (94만 건 전부 셈) |

### 남은 것

- **관리자 count 73ms**: 조건 없는 count 라 94만 건을 매번 센다. 관리자 화면이라 지금은 그대로 둔다.
  더 줄이려면 count 캐시나 `Slice`(전체 페이지 수 없음)를 써야 한다(M1 카테고리 count 와 같은 문제)
- **뒤 페이지 비용**: 501번째 페이지가 약 100ms 다. 건너뛰는 5,000행마다 주문상품·주문 조인까지 해서다(배송만 읽으면 16ms).
  필요해지면 배송 id 만 먼저 페이지로 읽고, 그 id 로 fetch join 하는 2단계 조회나 커서 방식으로 바꾼다

### 3단계: 구매자 배송 목록 제거 — 고칠 쿼리가 아니라 필요 없는 화면이었다

**증상**: 페이징 뒤에도 구매자 배송 목록만 거의 빨라지지 않았다(주문 9,213건 구매자: 전 279ms, 후 첫 페이지 209ms + count 57ms).

**원인**: 조건(`orders.buyer_id`)은 주문 테이블에, 정렬(`shipments.created_at`)은 배송 테이블에 있다.
인덱스는 테이블 하나 안에서만 순서를 가지므로 "이 구매자의 배송을 배송일 순으로" 담은 인덱스를 만들 수 없다.
그래서 그 구매자의 배송 1.1만 건을 전부 조인하고 정렬(filesort)한 뒤 10건만 남겼다.
세 화면이 API 하나를 같이 쓰면서, 판매자·관리자에 맞춘 `order by s.createdAt desc` 를 구매자 쿼리에도 그대로 붙인 것이다.

**검토한 해결책**

| 방법 | 내용 | 판단 |
|---|---|---|
| 정렬을 주문일로 변경 | 조건과 정렬이 같은 주문 테이블이 되어 M2 의 `(buyer_id, created_at)` 인덱스로 10건만 읽고 멈춤 | 쿼리는 빨라지지만 화면은 남음 |
| 배송 테이블에 `buyer_id` 복사 | 판매자처럼 배송 테이블에 `(buyer_id, created_at)` 인덱스 | 컬럼 중복, 동기화 부담 |
| **구매자 배송 목록 제거** | 구매자에게 이 화면이 필요한지부터 확인 | **채택** |

구매자 화면을 비교하면 마이페이지 주문 목록(M2)에 상품, 금액, 상태(배송 준비, 배송 중, 배송 완료)가 이미 있다.
배송 목록에만 있는 정보는 택배사와 송장번호 두 개뿐이었다. 실서비스도 구매자에게 별도 배송 목록을 두지 않고
주문 상세에서 송장을 보여 준다. 그래서 쿼리를 고치는 대신 조회 자체를 없앴다.

**바꾼 것**
- `GET /api/v1/shipments/me` 는 판매자(본인 판매분)·관리자(전체)만 쓴다. 구매자는 403(`SHIPPING-403-1`). `findByBuyerId` 삭제
- 주문 상세 `GET /api/v1/orders/{orderId}` 의 주문상품마다 `carrier`, `trackingNumber` 를 붙였다(배송 등록 전이면 null)
- 주문 목록(M2)은 상태만 보여 주는 화면이라 그대로 둔다. 목록 요청의 쿼리 수는 늘지 않는다
- 프론트: 헤더의 "배송" 메뉴는 판매자·관리자에게만 보이고, 주문 상세에 "택배사 · 송장번호" 줄을 보여 준다

```java
// 주문상품 id 로 배송을 한 번에 읽는다. 택배사·송장번호만 읽고 엔티티는 만들지 않는다
@Query("select new com.thock.back.market.shipping.out.ShipmentTracking(s.orderItem.id, s.carrier, s.trackingNumber) " +
        "from Shipment s where s.orderItem.id in :orderItemIds")
List<ShipmentTracking> findTrackingByOrderItemIds(@Param("orderItemIds") Collection<Long> orderItemIds);
```

**주문 상세 요청의 쿼리** (market-service SQL 로그와 EXPLAIN)

| 순서 | 쿼리 | type | key |
|---|---|---|---|
| 1 | 주문 `where id = ?` | const | PRIMARY |
| 2 | 주문상품 `where order_id = ?` (지연 로딩) | ref | order_id FK 인덱스 |
| 3 | 배송 `where order_item_id in (?)` | const | uk_market_shipment_order_item |

세 쿼리 모두 인덱스로 필요한 행만 읽는다. 배송 정보 때문에 늘어난 건 3번 하나다.

**결과**: 구매자 배송 목록의 209ms + count 57ms 쿼리가 없어졌다. 구매자는 주문 상세에서 인덱스 조회 1번으로 송장을 본다.

## 사용한 명령

```sql
EXPLAIN SELECT ... FROM market_order_items oi1_0 WHERE oi1_0.state = 'DELIVERED' AND oi1_0.delivered_at < now() - INTERVAL 7 DAY;
EXPLAIN ANALYZE SELECT ... FROM market_shipments s1_0 JOIN market_order_items oi1_0 ON ... JOIN market_orders o1_0 ON ...
WHERE s1_0.seller_id = 100 ORDER BY s1_0.created_at DESC;
```

```bash
# 요청당 SELECT 수 (market-service 의 SQL 메트릭)
curl -s http://localhost:8083/actuator/prometheus | grep market_http_db_select_queries | grep shipments
```

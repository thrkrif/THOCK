# M2. 내 주문 목록: 페이징 + (buyer_id, created_at) 인덱스

## 한 줄 요약

내 주문 목록이 구매자의 **전체 주문**을 주문상품과 함께 한 번에 읽고 있었다(주문 9,213건 구매자 166ms).
주문은 페이지 단위(기본 10건)로 끊어 읽고, 주문상품은 `IN` 한 번으로 가져오도록 바꿨다. 여기에 `(buyer_id, created_at)` 인덱스를 더하니
첫 페이지 조회가 **166ms → 0.17ms** 가 됐다. 응답은 `List` → `Page` 로 바뀌었고, 프론트 마이페이지도 함께 고쳤다.

이후 목록 전용 DTO(`OrderSummaryResponse`)를 만들어 카드에 필요한 컬럼만 읽게 했다. 쿼리 수(3개)는 그대로이고,
응답 크기가 **7.7KB → 2.8KB(−64%)** 로 줄었다. 쿼리는 원래 빨라서 응답 시간 차이는 작다([3-2](#3-2-목록-전용-dto-적용-전후)).

## 1. 무엇이 문제였나

```java
// 전: 구매자의 모든 주문 + 모든 주문상품
@Query("""
        select distinct o from Order o
        left join fetch o.items
        where o.buyer.id = :buyerId
        order by o.createdAt desc
        """)
List<Order> findByBuyerIdWithItemsOrderByCreatedAtDesc(@Param("buyerId") Long buyerId);
```

- 화면에는 주문이 10건 남짓 보이는데, 주문이 1만 건인 구매자는 1만 건과 그 주문상품을 전부 읽어 JSON 으로 내려보냈다
- 컬렉션 fetch join 이라 `LIMIT` 을 붙일 수도 없었다. Hibernate 는 컬렉션 fetch join 에 페이징을 걸면 DB 에서 끊지 않고
  전부 읽은 뒤 메모리에서 자른다
- 처음에는 인덱스만 추가해 봤다. 정렬(filesort)은 사라졌지만 전부 읽는 양은 그대로라 빨라지지 않았다(아래 표의 "전 쿼리" 행).
  문제는 인덱스가 아니라 **페이징이 없다는 것**이었다

## 2. 바꾼 것

### 2-1. 페이징 + 인덱스

```java
// 1단계: 주문만 페이지 단위로. 주문상품은 default_batch_fetch_size=100 으로 IN 한 번
@Query("select o from Order o where o.buyer.id = :buyerId")
Page<Order> findByBuyerId(@Param("buyerId") Long buyerId, Pageable pageable);
```

- 요청 한 번에 쿼리 3개: 주문 목록(`LIMIT`), `count`, 주문상품 `IN (...)`. 주문 수가 늘어도 개수는 그대로다
- 파생 쿼리(`findByBuyerId`)로 두면 Spring Data 가 `market_members` 를 LEFT JOIN 하므로, JPQL 로 FK(`buyer_id`)만 비교하게 했다
- 정렬은 `createdAt` 최신순/오래된순만 허용한다(`CreatedAtPageables`). 다른 값이 오면 최신순으로 처리한다.
  같은 시각 주문의 순서가 페이지마다 바뀌지 않게 `id` 를 같은 방향으로 덧붙인다
- `size` 는 최대 50. 기본은 10
- 인덱스 `idx_orders_buyer_created (buyer_id, created_at)` 추가(Flyway V7, 엔티티 `@Index`).
  InnoDB 보조 인덱스 끝에 PK 가 붙어 있어 `ORDER BY created_at, id` 까지 인덱스 순서로 읽는다

### 2-2. 목록 전용 DTO

1단계의 목록 API 는 상세용 `OrderDetailResponse` 를 같이 써서 배송지와 모든 주문상품(이미지, 단가, 수량, 상태)까지 내려줬다.
그런데 목록 카드는 날짜, 상태, 주문번호, 금액과 **"○○ 키보드 외 2건"** 형태의 제목만 보여 준다.
제목에 상품명과 상품 수가 필요해서 `market_orders` 만으로는 만들 수 없지만, 주문상품 전체가 필요하지도 않다.

```java
// 현재: 엔티티를 만들지 않고 카드에 쓰는 컬럼만 읽는다
@Query("select new ...OrderListRow(o.id, o.orderNumber, o.state, o.totalSalePrice, o.createdAt) " +
        "from Order o where o.buyer.id = :buyerId")
Page<OrderListRow> findListByBuyerId(@Param("buyerId") Long buyerId, Pageable pageable);

@Query("select new ...OrderItemName(i.order.id, i.productName) " +
        "from OrderItem i where i.order.id in :orderIds order by i.order.id, i.id")
List<OrderItemName> findNamesByOrderIds(@Param("orderIds") Collection<Long> orderIds);
```

- 쿼리는 그대로 3개다. `OrderRepositoryPagingTest` 가 문장 수 3개와 엔티티 로드 0건을 검사한다
- 대표 상품은 주문상품 `id` 가 가장 작은 것이다. `itemCount` 는 수량 합계가 아니라 상품 종류 수다
- 주문상품 전체와 배송지는 상세 API(`GET /api/v1/orders/{orderId}`)에서만 내려준다
- `market_orders` 에 대표 상품명과 상품 수를 컬럼으로 저장하면 주문상품 쿼리도 없앨 수 있다. 하지만 그 쿼리가 0.12ms 라서
  컬럼을 추가하고 기존 103만 건을 채울 만한 이득이 없어 하지 않았다

**Page 를 고른 이유**: 화면에 페이지 번호 이동(직접 입력)을 넣기로 해서 전체 페이지 수가 필요하다. `Slice` 는 다음 페이지가 있는지만 알아서
이 화면을 만들 수 없다. `Page` 의 `count` 는 `buyer_id` 인덱스 범위만 세서 주문 9,213건 구매자도 0.9ms 다.

## 3. 측정

### 3-1. 페이징 + 인덱스

아래 "후" 는 1단계(2-1) 쿼리다.

같은 SQL 을 21번 실행하고 `SHOW PROFILES` 시간의 중앙값(첫 실행 제외)을 썼다. 로컬 Docker MySQL 8.0, market_orders 103만 건.

| 쿼리 | 구매자 100 (주문 475건) | 구매자 4 (주문 9,213건) |
|---|---|---|
| 전 쿼리 (전체 + distinct join), 인덱스 없음 | 6.69ms | 165.85ms |
| 전 쿼리, 인덱스 추가 | 4.80ms | 205.93ms |
| **후: 첫 페이지 최신순, 인덱스 없음** | 0.59ms | 16.46ms |
| **후: 첫 페이지 최신순, 인덱스 추가** | **0.15ms** | **0.17ms** |
| 후: 첫 페이지 오래된순, 인덱스 추가 | 0.17ms | 0.15ms |
| 후: 41번째 페이지(offset 400), 인덱스 추가 | 0.53ms | 0.47ms |
| 후: 901번째 페이지(offset 9000), 인덱스 추가 | – | 14.21ms |
| 후: count | 0.14ms | 0.93ms |
| 후: 주문상품 IN (주문 10건) | 0.13ms | 0.16ms |

한 요청(목록 + count + 주문상품)으로 보면 구매자 4 기준 **약 166ms → 약 1.3ms** 다.

후 계획 (`buyer_id = 4`):

| 쿼리 | type | key | Extra |
|---|---|---|---|
| 최신순 `LIMIT 0,10` | ref | idx_orders_buyer_created | Backward index scan |
| 오래된순 `LIMIT 0,10` | ref | idx_orders_buyer_created | (filesort 없음) |
| count | ref | idx_orders_buyer_created | Using index |

#### 전 쿼리의 `distinct` 는 얼마였나

전 쿼리의 `select distinct o` 는 Hibernate 5 시절 관례다. 컬렉션 fetch join 은 주문상품 수만큼 같은 주문 행을 돌려줘서,
Hibernate 5 에서는 `distinct` 로 중복 주문 객체를 없앴다. 이 프로젝트는 Hibernate 6.6 이라 fetch join 중복을 메모리에서 자동으로 없앤다.
그래서 `distinct` 는 SQL 에 `DISTINCT` 를 붙이는 일만 했다. 조인 결과는 행마다 주문상품 id 가 달라 원래 중복이 없다.
그런데도 MySQL 은 중복을 확인하려고 임시 테이블을 만들었다(`Using temporary`, `Temporary table with deduplication` 12,263행).

`distinct` 만 뺀 쿼리를 같은 방법(21번 실행, 첫 실행 제외 중앙값)으로 쟀다. 같은 세션에서 두 번 돌린 범위다.
위 표와 측정 시점이 달라서 `distinct` 포함 쿼리도 다시 쟀다.

| 전 쿼리 | 구매자 100 (주문 475건) | 구매자 4 (주문 9,213건) |
|---|---|---|
| `distinct` 포함, 인덱스 없음 | 4.70~4.72ms | 159.88~164.69ms |
| `distinct` 제거, 인덱스 없음 | 2.88~3.02ms | 169.55~170.25ms |
| `distinct` 포함, 인덱스 추가 | 4.44~4.78ms | 229.65~233.66ms |
| `distinct` 제거, 인덱스 추가 | 2.87~3.10ms | 199.80~199.98ms |

`distinct` 를 빼면 실행 계획에서 `Using temporary` 가 사라진다.

| 쿼리 (`buyer_id = 4`) | key | Extra |
|---|---|---|
| `distinct` 포함, 인덱스 없음 | uk_orders_buyer_id_idempotency_key | Using temporary; Using filesort |
| `distinct` 제거, 인덱스 없음 | uk_orders_buyer_id_idempotency_key | Using filesort |
| `distinct` 포함, 인덱스 추가 | idx_orders_buyer_created | Backward index scan; Using temporary |
| `distinct` 제거, 인덱스 추가 | idx_orders_buyer_created | Backward index scan |

- 주문이 적은 구매자는 `distinct` 를 빼서 약 4.7ms → 3.0ms(약 −37%) 가 됐다. 임시 테이블 비용이 전체에서 차지하는 몫이 컸다
- 주문 9,213건 구매자는 거의 그대로였다(인덱스 없음 160~165 → 170ms, 인덱스 추가 230 → 200ms). 시간 대부분이
  주문 9,213건 읽기, 주문상품 9,213번 조회, 12,263행 반환에 들어가서 임시 테이블을 없애도 크게 줄지 않는다
- 결론: `distinct` 는 불필요한 비용이었지만 느린 원인은 아니었다. 큰 구매자를 빠르게 만든 것은 페이징(10건만 읽기)이다.
  지금 쿼리는 fetch join 도 `distinct` 도 쓰지 않는다

### 3-2. 목록 전용 DTO 적용 전후

여기서 "전" 은 1단계(페이징 + 인덱스, `OrderDetailResponse`), "후" 는 현재(`OrderSummaryResponse`)다. 인덱스와 데이터는 같다.

**API 응답 (HTTP)**: 전/후 jar 를 동시에 띄워 번갈아 순차 호출했다. 버전마다 워밍업 3,000회 뒤 케이스별 500회씩 두 번 쟀고, 표는 두 번의 값이다.
서비스를 직접 호출해서 게이트웨이와 실제 네트워크 시간은 빠져 있다.

| 요청 | 응답 크기 전 → 후 | 중앙값 전 | 중앙값 후 | p95 전 | p95 후 |
|---|---|---|---|---|---|
| 구매자 100, `size=10` | 7,701B → 2,755B (−64%) | 5.26 / 4.71ms | 4.87 / 4.53ms | 8.97 / 9.11ms | 8.27 / 8.78ms |
| 구매자 4, `size=10` | 7,706B → 2,754B (−64%) | 7.06 / 6.06ms | 6.49 / 5.64ms | 12.03 / 9.75ms | 10.27 / 9.15ms |
| 구매자 4, `size=50` | 36,479B → 10,880B (−70%) | 10.05 / 10.12ms | 7.99 / 7.66ms | 14.83 / 15.04ms | 11.57 / 12.27ms |

**SQL**: 3-1 과 같은 방법(21번 실행, 첫 실행 제외 중앙값)으로 두 번 쟀다. `count` 쿼리는 바뀌지 않아 뺐다.

| 쿼리 | 구매자 100 전 | 구매자 100 후 | 구매자 4 전 | 구매자 4 후 |
|---|---|---|---|---|
| 주문 목록 10건 | 0.17 / 0.15ms | 0.13 / 0.13ms | 0.15 / 0.15ms | 0.13 / 0.14ms |
| 주문상품 `IN` (주문 10건) | 0.16 / 0.17ms | 0.12 / 0.13ms | 0.17 / 0.15ms | 0.12 / 0.12ms |

- 확실한 효과는 **응답 크기**다. 기본 화면(`size=10`)에서 64% 줄었다
- 기본 화면의 응답 시간은 중앙값 기준 0.2~0.6ms(4~8%) 줄었다. 두 번 모두 후가 빨랐지만 회차 사이의 흔들림(최대 1ms)보다 작아서,
  사용자가 느낄 차이는 아니다. `size=50` 은 약 2~2.5ms(20~24%) 줄었다
- SQL 은 합쳐서 0.1ms 미만으로 줄었다. 읽는 행 수와 인덱스가 같고 컬럼만 줄었기 때문이다.
  `size=50` 의 차이는 대부분 DB 밖(엔티티 생성, JSON 변환, 전송)에서 줄어든 것으로 보인다(구간별로 따로 재지는 않았다)
- 결론: 큰 성능 개선(166ms → 1.3ms)은 페이징과 인덱스가 만들었다. DTO 분리는 응답 크기와 목록/상세의 역할 분리를 위한 변경이다

### 3-3. 주문 500건 구매자 기준 (단계별)

주문 9,213건 구매자는 더미 데이터가 몰려 생긴 극단값이다. 대표값으로 쓰려고 주문 500건, 주문당 상품 1~4개(각 125건, 상품 1,250건)인
측정용 더미 구매자(`buyer_id = 99000500`, 주문번호 `PERF500-…`)를 만들어 모든 단계를 한 번에 쟀다.
단계마다 21번 실행해 첫 실행을 뺀 중앙값을 구하는 것을 순서를 섞어 5회 반복했고, 표는 5회의 중앙값이다.

| 목록 쿼리 (누적 적용) | 시간 | 5회 범위 | Extra (주문 테이블) |
|---|---|---|---|
| 전 쿼리 (`distinct` + 전체 조회) | 6.96ms | 6.89~7.07ms | Using temporary; Using filesort |
| `distinct` 제거 | 3.43ms | 3.22~3.50ms | Using filesort |
| + `(buyer_id, created_at)` 인덱스 | 3.45ms | 3.34~3.73ms | Backward index scan |
| + 페이징 (10건) | **0.15ms** | 0.15~0.18ms | Backward index scan |
| + DTO 컬럼만 조회 | 0.14ms | 0.12~0.17ms | Backward index scan |
| (참고) 페이징만, 인덱스 없음 | 0.55ms | 0.53~0.59ms | |
| (참고) 전 쿼리 + 인덱스 | 5.97ms | 5.83~6.03ms | |

- `distinct` 제거만으로 약 51% 줄었다. 임시 테이블을 만들지 않기 때문이다
- 전체를 읽는 동안에는 인덱스를 더해도 차이가 없다(3.43 → 3.45ms). 페이징과 같이 쓰면 0.55 → 0.15ms 로 효과가 난다
- 부하 테스트의 슬로우 로그(100ms)에 잡힌 것은 이 구매자가 아니라 주문 475건 구매자의 조회다(4번, 평균 0.19초,
  `results/baseline/slow-baseline.summary.txt`). 단독으로 돌리면 약 7ms 라서, 0.19초에는 동시에 돌던 다른 쿼리의 영향이 섞여 있다

DTO 적용 전후의 API 응답(`size=10`, 3-2 와 같은 방법, 500회씩 두 번):

| | 전 (`OrderDetailResponse`) | 후 (`OrderSummaryResponse`) |
|---|---|---|
| 응답 본문 크기 | 11,142B | 2,800B (−75%) |
| 중앙값 | 5.11 / 4.72ms | 4.80 / 4.46ms |

- 응답 크기는 market-service 가 내려주는 HTTP 본문(JSON) 크기다. gzip 압축은 쓰지 않는다
- 시간은 market-service 를 직접 호출한 값이다. 게이트웨이, 실제 네트워크, 브라우저 렌더링까지 포함한 E2E 측정은 아니다

## 4. 남은 한계

- offset 페이징이라 뒤 페이지일수록 앞 행을 건너뛰는 비용이 든다. 901번째 페이지가 14ms 다.
  주문이 그만큼 많은 구매자는 드물고, 그 페이지까지 가는 일은 더 드물어서 지금은 그대로 둔다.
  필요해지면 마지막으로 본 `(created_at, id)` 다음부터 읽는 커서 방식으로 바꾼다
- 전 쿼리(전체를 읽는 방식)에서는 같은 인덱스가 오히려 느렸다(166 → 206ms). 인덱스 효과는 쿼리 모양에 따라 달라서 페이징과 같이 재야 했다

## 5. API 변경 (프론트 영향)

`GET /api/v1/orders?page=0&size=10&sort=createdAt,desc`

- 응답이 배열에서 Spring `Page` JSON 으로 바뀌었다: `content`, `totalElements`, `totalPages`, `number`, `size` 등
  (상품 목록 API 와 같은 형태)
- `content` 의 원소는 `OrderDetailResponse` 에서 `OrderSummaryResponse` 로 바뀌었다. `items`, 배송지, 정가, 할인 금액, 결제 시간은 목록에서 빠졌다

  ```json
  {
    "orderId": 11000005,
    "orderNumber": "ORDER-20261224-DUMMY0000003",
    "state": "PAYMENT_COMPLETED",
    "totalSalePrice": 438300,
    "createdAt": "2026-12-24T20:20:43.097148",
    "representativeProductName": "Royal Kludge Mini M499996 Silent 60%",
    "itemCount": 3
  }
  ```
- 프론트(`beadv4-4-Refactoring-FE-Deploy`, 이 저장소에서는 git 추적 제외) 마이페이지 주문 내역 탭:
  총 건수, 최신순/오래된순 선택, 이전/다음, 페이지 번호 입력 이동을 추가했다.
  카드 제목은 `items` 대신 `representativeProductName` 과 `itemCount` 로 만든다

## 사용한 명령

```sql
CREATE INDEX idx_orders_buyer_created ON market_orders (buyer_id, created_at);

-- 1단계 쿼리 (Hibernate 가 만드는 SQL 과 같은 모양)
EXPLAIN SELECT * FROM market_orders WHERE buyer_id = 4 ORDER BY created_at DESC, id DESC LIMIT 0, 10;
EXPLAIN SELECT count(id) FROM market_orders WHERE buyer_id = 4;
SELECT * FROM market_order_items WHERE order_id IN (/* 첫 페이지 주문 10건 */);

-- 현재 쿼리 (목록 전용 DTO). count 는 위와 같다
SELECT id, order_number, state, total_sale_price, created_at FROM market_orders
  WHERE buyer_id = 4 ORDER BY created_at DESC, id DESC LIMIT 0, 10;
SELECT order_id, product_name FROM market_order_items
  WHERE order_id IN (/* 첫 페이지 주문 10건 */) ORDER BY order_id, id;

-- 전 쿼리에서 distinct 만 뺀 것. 인덱스 없음 비교는 IGNORE INDEX (idx_orders_buyer_created)
EXPLAIN ANALYZE SELECT o.*, i.* FROM market_orders o
  LEFT JOIN market_order_items i ON i.order_id = o.id
  WHERE o.buyer_id = 4 ORDER BY o.created_at DESC;

-- 시간 측정: 같은 문장 21번 실행 후
SET profiling_history_size = 100; SET profiling = 1;
SHOW PROFILES;
```

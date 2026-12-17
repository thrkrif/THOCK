-- M2: 내 주문 목록 페이징 (WHERE buyer_id = ? ORDER BY created_at, id LIMIT ?)
--  * 인덱스 순서대로 앞에서 페이지 크기만큼만 읽고 멈춘다(filesort 없음). 오래된순은 Backward index scan.
--  * InnoDB 보조 인덱스는 PK(id)를 끝에 포함하므로 (buyer_id, created_at, id) 정렬까지 인덱스로 처리된다.
--  * 페이지 count(*) 도 이 인덱스 범위만 센다.
-- 보조 인덱스 추가는 InnoDB online DDL(ALGORITHM=INPLACE, LOCK=NONE)이라 쓰기를 막지 않는다.
CREATE INDEX idx_orders_buyer_created ON market_orders (buyer_id, created_at);

-- 취소 주문 정리 스케줄러(OrderCleanupScheduler) 제거로 (state, cancel_date) 인덱스를 쓰는 쿼리가 없어졌다.
-- 인덱스 삭제는 메타데이터 변경이라 테이블 크기와 관계없이 빠르다.
DROP INDEX idx_orders_state_cancel_date ON market_orders;

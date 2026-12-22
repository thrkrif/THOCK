-- [M4] 관리자 배송 목록(전체 배송 최신순 페이지 조회)이 정렬 없이 앞 페이지만 읽도록 한다
CREATE INDEX idx_shipments_created ON market_shipments (created_at);

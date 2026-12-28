-- 주문별 재고 예약 기록. 예약, 해제, 구매 확정이 같은 주문에 두 번 와도 한 번만 반영하는 기준이 된다.
CREATE TABLE IF NOT EXISTS product_stock_reservations
(
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    order_number VARCHAR(50) NOT NULL,
    product_id   BIGINT      NOT NULL,
    quantity     INT         NOT NULL,
    status       VARCHAR(20) NOT NULL,
    created_at   DATETIME(6) DEFAULT NULL,
    updated_at   DATETIME(6) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_stock_reservations_order_product (order_number, product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

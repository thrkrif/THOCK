-- 주문 Saga에서 쓰는 주문 상태와 취소 사유를 ENUM에 추가한다.
-- 목록 끝에 추가하면 메타데이터만 바뀐다. 중간에 넣으면 테이블 전체를 복사하므로, 지금 정의를 읽어 그 뒤에 붙인다.
-- 컬럼이 ENUM이 아니거나 값이 이미 있으면 아무것도 하지 않는다.
SET @add_order_state = (
    SELECT IF(COLUMN_TYPE LIKE 'enum(%' AND COLUMN_TYPE NOT LIKE '%PENDING_STOCK%',
              CONCAT('ALTER TABLE market_orders MODIFY COLUMN state ',
                     TRIM(TRAILING ')' FROM COLUMN_TYPE), ',''PENDING_STOCK'') NOT NULL'),
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_orders' AND COLUMN_NAME = 'state');
PREPARE stmt FROM @add_order_state;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @add_item_reasons = (
    SELECT IF(COLUMN_TYPE LIKE 'enum(%' AND COLUMN_TYPE NOT LIKE '%STOCK_CHECK_FAILED%',
              CONCAT('ALTER TABLE market_order_items MODIFY COLUMN cancel_reason_type ',
                     TRIM(TRAILING ')' FROM COLUMN_TYPE), ',''OUT_OF_STOCK'',''STOCK_CHECK_FAILED'',''PAYMENT_FAILED'') NULL'),
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_order_items' AND COLUMN_NAME = 'cancel_reason_type');
PREPARE stmt FROM @add_item_reasons;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @add_history_reasons = (
    SELECT IF(COLUMN_TYPE LIKE 'enum(%' AND COLUMN_TYPE NOT LIKE '%STOCK_CHECK_FAILED%',
              CONCAT('ALTER TABLE market_order_cancel_history MODIFY COLUMN cancel_reason_type ',
                     TRIM(TRAILING ')' FROM COLUMN_TYPE), ',''OUT_OF_STOCK'',''STOCK_CHECK_FAILED'',''PAYMENT_FAILED'') NOT NULL'),
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'market_order_cancel_history' AND COLUMN_NAME = 'cancel_reason_type');
PREPARE stmt FROM @add_history_reasons;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

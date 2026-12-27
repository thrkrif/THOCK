package com.thock.back.product.domain;

public enum StockReservationStatus {
    RESERVED,   // 재고를 잡고 있다
    RELEASED,   // 주문이 취소돼 재고를 풀었다
    COMMITTED   // 구매가 확정돼 재고에서 뺐다
}

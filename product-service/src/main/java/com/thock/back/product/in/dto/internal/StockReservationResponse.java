package com.thock.back.product.in.dto.internal;

import java.util.List;

/**
 * 재고 예약 결과. 재고가 부족한 것도 정상 응답으로 알려서, 받는 쪽이 오류를 "결과를 모름"으로 다룰 수 있게 한다.
 *
 * @param outOfStockProductIds 재고가 부족해 예약하지 못한 상품. 이미 취소된 주문이라 예약하지 않았으면 비어 있다
 */
public record StockReservationResponse(boolean reserved, List<Long> outOfStockProductIds) {
}

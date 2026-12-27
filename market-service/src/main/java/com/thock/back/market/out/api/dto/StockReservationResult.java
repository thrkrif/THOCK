package com.thock.back.market.out.api.dto;

import java.util.List;

/** 재고 예약 결과. 재고 부족도 정상 응답으로 오므로, 예외가 나면 예약됐는지 모르는 것이다 */
public record StockReservationResult(boolean reserved, List<Long> outOfStockProductIds) {
}

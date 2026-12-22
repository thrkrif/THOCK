package com.thock.back.market.shipping.out;

/**
 * 구매자 주문 상세에 붙이는 배송 추적 정보.
 * 주문 상세는 상태를 주문상품(OrderItemState)으로 이미 보여 주므로, 배송에서는 택배사·송장번호만 읽는다.
 */
public record ShipmentTracking(Long orderItemId, String carrier, String trackingNumber) {
}

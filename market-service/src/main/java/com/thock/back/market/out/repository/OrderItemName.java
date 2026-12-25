package com.thock.back.market.out.repository;

/** 내 주문 목록의 카드 제목("○○ 외 N건")을 만들 때 쓰는 주문상품 컬럼만 읽는다. */
public record OrderItemName(Long orderId, String productName) {
}

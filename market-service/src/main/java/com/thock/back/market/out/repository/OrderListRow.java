package com.thock.back.market.out.repository;

import com.thock.back.market.domain.OrderState;

import java.time.LocalDateTime;

/** 내 주문 목록 카드에 쓰는 주문 컬럼만 읽는다. */
public record OrderListRow(
        Long orderId,
        String orderNumber,
        OrderState state,
        Long totalSalePrice,
        LocalDateTime createdAt
) {
}

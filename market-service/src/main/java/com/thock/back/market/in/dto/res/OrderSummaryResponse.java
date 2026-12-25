package com.thock.back.market.in.dto.res;

import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderListRow;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;

/** 주문 목록용. 주문상품 전체와 배송지는 주문 상세(OrderDetailResponse)에서만 내려준다. */
public record OrderSummaryResponse(
        @Schema(description = "주문 ID", example = "1")
        Long orderId,

        @Schema(description = "주문 번호", example = "ORDER-20250129-A1B2C3D4")
        String orderNumber,

        @Schema(description = "주문 상태", example = "PAYMENT_COMPLETED")
        OrderState state,

        @Schema(description = "총 판매가", example = "240000")
        Long totalSalePrice,

        @Schema(description = "주문 생성 시간", example = "2025-01-29T14:30:00")
        LocalDateTime createdAt,

        @Schema(description = "대표 상품명(첫 번째 주문 상품). 주문 상품이 없으면 null", example = "기계식 키보드")
        String representativeProductName,

        @Schema(description = "주문 상품 종류 수(수량 합계가 아님)", example = "3")
        int itemCount
) {

    /** productNames: 주문상품 id 순서의 상품명 */
    public static OrderSummaryResponse of(OrderListRow order, List<String> productNames) {
        return new OrderSummaryResponse(
                order.orderId(),
                order.orderNumber(),
                order.state(),
                order.totalSalePrice(),
                order.createdAt(),
                productNames.isEmpty() ? null : productNames.get(0),
                productNames.size());
    }
}

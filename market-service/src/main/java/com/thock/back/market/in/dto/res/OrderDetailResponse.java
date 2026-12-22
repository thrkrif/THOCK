package com.thock.back.market.in.dto.res;

import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderItemState;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.shipping.out.ShipmentTracking;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public record OrderDetailResponse (
        @Schema(description = "주문 ID", example = "1")
        Long orderId,

        @Schema(description = "주문 번호", example = "ORDER-20250129-A1B2C3D4")
        String orderNumber,

        @Schema(description = "주문 상태", example = "PAYMENT_COMPLETED")
        OrderState state,

        @Schema(description = "총 정가", example = "300000")
        Long totalPrice,

        @Schema(description = "총 판매가", example = "240000")
        Long totalSalePrice,

        @Schema(description = "총 할인 금액", example = "60000")
        Long totalDiscountAmount,

        @Schema(description = "배송지 - 우편번호", example = "06234")
        String zipCode,

        @Schema(description = "배송지 - 기본 주소", example = "서울특별시 강남구 테헤란로 123")
        String baseAddress,

        @Schema(description = "배송지 - 상세 주소", example = "ABC빌딩 4층")
        String detailAddress,

        @Schema(description = "주문 생성 시간", example = "2025-01-29T14:30:00")
        LocalDateTime createdAt,

        @Schema(description = "결제 완료 시간", example = "2025-01-29T14:35:00")
        LocalDateTime paymentDate,

        @Schema(description = "주문 상품 목록")
        List<OrderItemDto> items
)
{

    /** 주문 목록용. 배송 정보(택배사·송장번호)는 비워 둔다. */
    public static OrderDetailResponse from(Order order) {
        return from(order, Map.of());
    }

    /** 주문 상세용. trackings: 주문상품 id → 배송 추적 정보(배송 등록 전이면 없음). */
    public static OrderDetailResponse from(Order order, Map<Long, ShipmentTracking> trackings) {
        return new OrderDetailResponse(
                order.getId(),
                order.getOrderNumber(),
                order.getState(),
                order.getTotalPrice(),
                order.getTotalSalePrice(),
                order.getTotalDiscountAmount(),
                order.getShippingAddress().getZipCode(),
                order.getShippingAddress().getBaseAddress(),
                order.getShippingAddress().getDetailAddress(),
                order.getCreatedAt(),
                order.getPaymentDate(),
                order.getItems().stream()
                        .map(item -> OrderItemDto.from(item, trackings.get(item.getId())))
                        .toList());
    }

    public record OrderItemDto (
            @Schema(description = "주문 상품 ID", example = "1")
            Long orderItemId,

            @Schema(description = "상품 ID", example = "100")
            Long productId,

            @Schema(description = "상품명", example = "기계식 키보드")
            String productName,

            @Schema(description = "상품 이미지 URL", example = "https://example.com/images/keyboard.jpg")
            String productImageUrl,

            @Schema(description = "정가 (단가)", example = "150000")
            Long price,

            @Schema(description = "판매가 (단가)", example = "120000")
            Long salePrice,

            @Schema(description = "수량", example = "2")
            Integer quantity,

            @Schema(description = "주문 상품 상태", example = "PAYMENT_COMPLETED")
            OrderItemState state,

            @Schema(description = "총 판매가 (수량 × 판매가)", example = "240000")
            Long totalSalePrice,

            @Schema(description = "택배사 (주문 상세에서만, 배송 등록 전이면 null)", example = "CJ대한통운")
            String carrier,

            @Schema(description = "송장번호 (주문 상세에서만, 배송 등록 전이면 null)", example = "640000000001")
            String trackingNumber
    )
    {
        public static OrderItemDto from(OrderItem item, ShipmentTracking tracking) {
            return new OrderItemDto(
                    item.getId(),
                    item.getProductId(),
                    item.getProductName(),
                    item.getProductImageUrl(),
                    item.getPrice(),
                    item.getSalePrice(),
                    item.getQuantity(),
                    item.getState(),
                    item.getTotalSalePrice(),
                    tracking == null ? null : tracking.carrier(),
                    tracking == null ? null : tracking.trackingNumber()
                    );
        }
    }
}

package com.thock.back.shared.payment.dto;

/**
 * @param refundId 환불 요청마다 다른 ID. 주문, 금액, 사유가 같은 요청도 서로 구분한다.
 *                 이 필드가 생기기 전에 발행된 이벤트에는 없으므로 null일 수 있다
 */
public record PaymentCancelRequestDto(
        String orderId,
        String cancelReason,
        Long amount, // amount == totalSalePrice 이면 전액 환불 ? 부분 환불
        String refundId
) {}

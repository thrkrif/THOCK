package com.thock.back.shared.payment.dto;

/**
 * @param refundId 환불을 요청할 때 받은 ID. 한 주문의 환불이 여러 번이고 금액이 같아도 서로 구분한다.
 *                 이 필드가 생기기 전에 발행된 이벤트에는 없으므로 null일 수 있다
 */
public record RefundResponseDto(
        Long memberId,
        String orderId,
        Long amount,
        String refundId
) {
    public RefundResponseDto(Long memberId, String orderId, Long amount) {
        this(memberId, orderId, amount, null);
    }
}

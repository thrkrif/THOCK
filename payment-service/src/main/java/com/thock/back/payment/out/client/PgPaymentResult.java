package com.thock.back.payment.out.client;

/**
 * PG가 알려 준 결제 결과.
 *
 * @param pgOrderNumber PG에 보냈던 주문 번호. 오류 응답이면 null이다
 * @param amount        결제 금액. 오류 응답이면 null이다
 * @param balance       결제 금액 중 아직 취소하지 않고 남은 금액. 오류 응답이면 null이다
 * @param reason        PG의 결제 상태나 오류 내용. 로그에 남긴다
 */
public record PgPaymentResult(Status status, String pgOrderNumber, Long amount, Long balance, String reason) {

    public enum Status {
        APPROVED,      // 승인됐다. 돈이 나갔다
        NOT_APPROVED,  // 승인되지 않았다. 카드사가 거절했거나, 만료됐거나, 없는 결제다
        NOT_YET,       // 사용자 인증만 끝났고 아직 승인되지 않았다
        UNKNOWN        // 응답을 받지 못했거나 판단할 수 없다. 돈이 나갔을 수 있다
    }

    static PgPaymentResult withoutPayment(Status status, String reason) {
        return new PgPaymentResult(status, null, null, null, reason);
    }
}

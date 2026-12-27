package com.thock.back.payment.domain;

public enum PaymentStatus {
    REQUESTED,   // 주문에서 결제 요청 받은 상태
    PG_PENDING,  // PG에 승인을 요청했고 아직 결과를 모르는 상태
    COMPLETED,   // 지갑까지 모두 반영 완료
    FAILED,      // 실패
    CANCELED,     // 취소
    PARTIALLY_CANCELED, // 부분 취소
    CANCELED_PENDING // 취소 진행 중
}

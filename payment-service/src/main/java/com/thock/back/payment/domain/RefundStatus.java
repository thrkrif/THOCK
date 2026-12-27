package com.thock.back.payment.domain;

public enum RefundStatus {
    REQUESTED, // 환불 요청을 받았고 아직 끝나지 않은 상태
    COMPLETED  // PG와 예치금에 모두 돌려준 상태
}

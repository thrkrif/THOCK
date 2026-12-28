package com.thock.back.payment.out.client;

/**
 * PG에 취소를 요청한 결과.
 *
 * @param reason PG의 결제 상태나 오류 내용. 로그에 남긴다
 */
public record PgCancelResult(Status status, String reason) {

    public enum Status {
        CANCELED, // 취소됐다
        FAILED,   // PG가 오류로 답했다. 같은 멱등키로 다시 요청해도 같은 오류를 받는다
        UNKNOWN   // 응답을 받지 못했다. 취소됐을 수 있다
    }
}

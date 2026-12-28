package com.thock.back.payment.domain;

import com.thock.back.global.jpa.entity.BaseIdAndTime;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDateTime;

import static jakarta.persistence.FetchType.LAZY;

/** 환불 요청 하나. 끝날 때까지 PaymentRefundScheduler가 다시 시도한다. */
@Entity
@Getter
@NoArgsConstructor
@Table(name = "payment_refunds",
        uniqueConstraints = @UniqueConstraint(name = "uk_payment_refunds_refund_id", columnNames = "refund_id"),
        // 처리할 환불을 찾는 PaymentRefundScheduler용
        indexes = @Index(name = "idx_payment_refunds_status_next_attempt_at", columnList = "status, next_attempt_at"))
public class PaymentRefund extends BaseIdAndTime {

    // 토스는 200자보다 긴 취소 사유를 받지 않는다
    private static final int MAX_REASON_LENGTH = 200;
    private static final int MAX_RETRY_MINUTES = 60;

    @ManyToOne(fetch = LAZY, optional = false)
    private Payment payment;

    @Column(nullable = false, length = 100)
    private String refundId;

    @Column(nullable = false)
    private Long amount;

    /** 환불 금액 중 PG로 돌려줄 몫 */
    @Column(nullable = false)
    private Long pgAmount;

    @Column(nullable = false, length = MAX_REASON_LENGTH)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RefundStatus status;

    /** PG에 취소를 요청할 때 쓰는 멱등키 */
    @Column(nullable = false, length = 120)
    private String idempotencyKey;

    @Column(nullable = false)
    private int attempts;

    @Column(nullable = false)
    private LocalDateTime nextAttemptAt;

    @Version // 여러 서버가 같은 환불을 함께 시작하지 못하게 한다
    private Long version;

    public PaymentRefund(Payment payment, String refundId, Long amount, Long pgAmount, String reason) {
        this.payment = payment;
        this.refundId = refundId;
        this.amount = amount;
        this.pgAmount = pgAmount;
        this.reason = StringUtils.truncate(reason, MAX_REASON_LENGTH);
        this.status = RefundStatus.REQUESTED;
        this.idempotencyKey = refundId;
        this.attempts = 0;
        this.nextAttemptAt = LocalDateTime.now();
    }

    /** 환불 금액 중 예치금으로 돌려줄 몫 */
    public Long getWalletAmount() {
        return amount - pgAmount;
    }

    public boolean isDue(LocalDateTime now) {
        return status == RefundStatus.REQUESTED && !nextAttemptAt.isAfter(now);
    }

    /** 시도를 시작하면서, 끝내지 못했을 때 다시 시도할 시각을 정한다. 1분, 2분, 4분으로 늘려 가며 최대 1시간 뒤다. */
    public void startAttempt(LocalDateTime now) {
        nextAttemptAt = now.plusMinutes(Math.min(1L << Math.min(attempts, 6), MAX_RETRY_MINUTES));
        attempts++;
    }

    public void renewIdempotencyKey() {
        idempotencyKey = refundId + "-" + attempts;
    }

    public void complete() {
        status = RefundStatus.COMPLETED;
    }
}

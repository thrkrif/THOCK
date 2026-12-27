package com.thock.back.payment.app;

import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentRefund;
import com.thock.back.payment.out.client.PgCancelResult;
import com.thock.back.payment.out.client.PgPaymentResult;
import com.thock.back.payment.out.client.TossPaymentClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 환불 흐름을 조율한다: 시도 저장 → PG 취소 → 결과 저장.
 * PG는 트랜잭션 밖에서 호출하고 DB 작업은 PaymentRefundTransaction에 맡긴다. 여기에 @Transactional을 붙이면
 * PG 응답을 기다리는 동안 커넥션을 점유하고, 실패했을 때 저장해 둔 시도까지 롤백된다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentRefundUseCase {
    private final PaymentRefundTransaction paymentRefundTransaction;
    private final TossPaymentClient tossPaymentClient;

    /** 저장된 환불을 한 번 시도한다. 끝내지 못한 환불은 그대로 남아 다음 시도 시각에 다시 처리된다. */
    public void process(Long id) {
        paymentRefundTransaction.start(id).ifPresent(refund -> {
            if (refund.getPgAmount() == 0 || cancelPg(refund)) {
                paymentRefundTransaction.complete(id);
                log.info("환불 완료 - orderId={}, refundId={}, amount={}, pgAmount={}",
                        refund.getPayment().getOrderId(), refund.getRefundId(), refund.getAmount(), refund.getPgAmount());
            }
        });
    }

    /** @return PG 몫이 취소됐다고 확인했으면 true */
    private boolean cancelPg(PaymentRefund refund) {
        Payment payment = refund.getPayment();
        long before = payment.pgBalanceAfter(payment.getRefundedAmount());
        long after = before - refund.getPgAmount();

        // 앞선 시도가 반영됐는데 응답만 받지 못했을 수 있으므로, 취소하기 전에 PG에 남은 금액부터 확인한다
        PgPaymentResult current = tossPaymentClient.find(payment.getPaymentKey());
        if (current.balance() == null) {
            log.warn("PG에 남은 금액을 확인하지 못해 환불을 미룹니다 - orderId={}, refundId={}, attempts={}, reason={}",
                    payment.getOrderId(), refund.getRefundId(), refund.getAttempts(), current.reason());
            return false;
        }
        if (current.balance() == after) {
            return true;
        }
        if (current.balance() != before) {
            // 우리가 모르는 취소가 있다. 더 돌려줄 수도 있으므로 취소하지 않는다
            log.error("PG에 남은 금액이 예상과 달라 환불하지 않습니다 - orderId={}, refundId={}, expected={}, actual={}",
                    payment.getOrderId(), refund.getRefundId(), before, current.balance());
            return false;
        }

        PgCancelResult result = tossPaymentClient.cancel(
                payment.getPaymentKey(), refund.getPgAmount(), refund.getReason(), refund.getIdempotencyKey());
        switch (result.status()) {
            case CANCELED -> {
                return true;
            }
            case FAILED -> {
                // 토스는 같은 멱등키에 첫 응답을 다시 주므로, 키를 바꿔야 다음 시도가 처리된다
                paymentRefundTransaction.renewIdempotencyKey(refund.getId());
                log.error("PG가 환불을 처리하지 않았습니다 - orderId={}, refundId={}, attempts={}, reason={}",
                        payment.getOrderId(), refund.getRefundId(), refund.getAttempts(), result.reason());
            }
            case UNKNOWN -> log.warn("환불 결과를 알 수 없어 다시 확인합니다 - orderId={}, refundId={}, attempts={}, reason={}",
                    payment.getOrderId(), refund.getRefundId(), refund.getAttempts(), result.reason());
        }
        return false;
    }
}

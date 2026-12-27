package com.thock.back.payment.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.dto.request.PaymentConfirmRequestDto;
import com.thock.back.payment.domain.dto.response.PaymentConfirmResponseDto;
import com.thock.back.payment.out.client.PgPaymentResult;
import com.thock.back.payment.out.client.PgPaymentResult.Status;
import com.thock.back.payment.out.client.TossPaymentClient;
import com.thock.back.shared.payment.domain.PgOrderNumber;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 결제 승인 흐름을 조율한다: 확인 중으로 저장 → PG 승인 → 결과 저장.
 * PG는 트랜잭션 밖에서 호출하고 DB 작업은 PaymentConfirmTransaction에 맡긴다. 여기에 @Transactional을 붙이면
 * PG 응답을 기다리는 동안 커넥션을 점유하고, 실패했을 때 승인을 요청했다는 기록까지 롤백된다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentConfirmUseCase {
    // 토스는 인증 후 10분이 지나면 승인하지 않는다. 그때까지 승인되지 않은 결제는 앞으로도 승인되지 않는다
    private static final Duration PG_CONFIRM_LIMIT = Duration.ofMinutes(10);

    private final PaymentConfirmTransaction paymentConfirmTransaction;
    private final TossPaymentClient tossPaymentClient;

    public PaymentConfirmResponseDto confirmPayment(PaymentConfirmRequestDto req) {
        String orderId = PgOrderNumber.toOrderNumber(req.getOrderId());

        if (paymentConfirmTransaction.start(orderId, req.getPaymentKey(), req.getAmount())) {
            PgPaymentResult result = tossPaymentClient.confirm(req.getPaymentKey(), req.getOrderId(), req.getAmount());
            switch (applyOrKeepPending(orderId, req.getPaymentKey(), req.getAmount(), result)) {
                case APPROVED -> { }
                case NOT_APPROVED -> throw new CustomException(ErrorCode.TOSS_CONFIRM_FAIL);
                case NOT_YET, UNKNOWN -> throw new CustomException(ErrorCode.PAYMENT_CONFIRM_PENDING);
            }
        }
        return new PaymentConfirmResponseDto(orderId, PaymentStatus.COMPLETED);
    }

    /** 확인 중으로 남은 결제를 PG에 조회해 확정한다. 아직 알 수 없으면 그대로 두고 다음에 다시 조회한다. */
    public void resolvePending(Payment payment) {
        PgPaymentResult result = tossPaymentClient.find(payment.getPaymentKey());

        if (result.status() == Status.NOT_YET
                && payment.getUpdatedAt().isBefore(LocalDateTime.now().minus(PG_CONFIRM_LIMIT))) {
            paymentConfirmTransaction.revert(payment.getOrderId(), payment.getPaymentKey());
            log.warn("승인 가능 시간이 지나 결제를 되돌렸습니다 - orderId={}", payment.getOrderId());
            return;
        }
        apply(payment.getOrderId(), payment.getPaymentKey(), payment.getPgAmount(), result);
    }

    private Status applyOrKeepPending(String orderId, String paymentKey, Long pgAmount, PgPaymentResult result) {
        try {
            return apply(orderId, paymentKey, pgAmount, result);
        } catch (RuntimeException e) {
            // 돈이 나갔을 수 있으므로 실패로 답하지 않는다. 확인 중으로 남은 결제는 스케줄러가 다시 확정한다
            log.error("승인 결과를 저장하지 못했습니다 - orderId={}, result={}", orderId, result.status(), e);
            return Status.UNKNOWN;
        }
    }

    private Status apply(String orderId, String paymentKey, Long pgAmount, PgPaymentResult result) {
        Status status = verify(orderId, pgAmount, result);
        switch (status) {
            case APPROVED -> {
                paymentConfirmTransaction.complete(orderId, paymentKey);
                log.info("결제 승인 완료 - orderId={}, pgAmount={}", orderId, pgAmount);
            }
            case NOT_APPROVED -> {
                paymentConfirmTransaction.revert(orderId, paymentKey);
                log.warn("승인되지 않아 결제를 되돌렸습니다 - orderId={}, reason={}", orderId, result.reason());
            }
            case NOT_YET, UNKNOWN ->
                    log.warn("결제 결과를 알 수 없어 확인 중으로 둡니다 - orderId={}, reason={}", orderId, result.reason());
        }
        return status;
    }

    // 결제 키는 브라우저에서 받은 값이라 이미 결제한 다른 주문의 것일 수 있다. 승인됐더라도 이 주문의 결제인지 확인한다
    private Status verify(String orderId, Long pgAmount, PgPaymentResult result) {
        if (result.status() != Status.APPROVED) {
            return result.status();
        }
        if (!orderId.equals(PgOrderNumber.toOrderNumber(result.pgOrderNumber()))) {
            log.error("다른 주문의 결제 키입니다 - orderId={}, pgOrderNumber={}", orderId, result.pgOrderNumber());
            return Status.NOT_APPROVED;
        }
        if (!pgAmount.equals(result.amount())) {
            // 금액은 승인을 요청하기 전에 확인하므로 일어나지 않아야 한다. 돈이 나갔으니 되돌리지 않고 확인 중으로 남긴다
            log.error("승인된 금액이 다릅니다 - orderId={}, expected={}, actual={}", orderId, pgAmount, result.amount());
            return Status.UNKNOWN;
        }
        return Status.APPROVED;
    }
}

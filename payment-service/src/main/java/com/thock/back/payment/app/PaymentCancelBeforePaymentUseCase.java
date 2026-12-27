package com.thock.back.payment.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.out.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentCancelBeforePaymentUseCase {
    private final PaymentRepository paymentRepository;

    /**
     * 결제하기 전에 취소된 주문의 결제를 취소한다.
     * 승인 중이거나 이미 완료된 결제는 덮어쓰지 않는다. 덮어쓰면 돈은 나갔는데 취소된 결제로 남는다.
     **/
    public void cancelBeforePayment(String orderId) {
        log.info("결제 전 환불 신청 - orderId={}", orderId);
        Payment payment = paymentRepository.findByOrderIdForUpdate(orderId)
                .orElseThrow(() -> {
                    log.warn("결제 조회 실패 - orderId={}", orderId);
                    return new CustomException(ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER);
                });
        if (payment.getStatus() != PaymentStatus.REQUESTED) {
            log.warn("결제 전 취소를 무시합니다 - orderId={}, status={}", orderId, payment.getStatus());
            return;
        }
        payment.updatePaymentStatus(PaymentStatus.CANCELED);
        paymentRepository.save(payment);
        payment.createPaymentLogEvent();
        log.info("결제 전 환불 완료- orderId={}, refundedAmount={}", orderId, payment.getAmount());
    }
}

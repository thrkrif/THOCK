package com.thock.back.payment.app.scheduler;

import com.thock.back.payment.app.PaymentConfirmUseCase;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.out.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 확인 중(PG_PENDING)으로 남은 결제를 PG에 조회해 확정한다.
 * PG 응답을 받지 못했거나, 승인된 뒤 저장에 실패했거나, 도중에 서버가 종료되면 확인 중으로 남는다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentConfirmScheduler {
    // 승인을 요청하고 있는 결제를 건드리지 않도록 승인 요청의 최대 대기 시간(연결 3초 + 응답 10초)보다 길게 둔다
    private static final Duration CHECK_AFTER = Duration.ofMinutes(1);

    private final PaymentRepository paymentRepository;
    private final PaymentConfirmUseCase paymentConfirmUseCase;

    @Scheduled(fixedDelayString = "${payment.confirm.check-interval-ms:60000}")
    public void resolvePendingPayments() {
        for (Payment payment : paymentRepository.findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAt(
                PaymentStatus.PG_PENDING, LocalDateTime.now().minus(CHECK_AFTER))) {
            try {
                paymentConfirmUseCase.resolvePending(payment);
            } catch (Exception e) {
                // 한 건이 실패해도 나머지는 계속 확인한다
                log.error("확인 중인 결제를 확정하지 못했습니다 - orderId={}", payment.getOrderId(), e);
            }
        }
    }
}

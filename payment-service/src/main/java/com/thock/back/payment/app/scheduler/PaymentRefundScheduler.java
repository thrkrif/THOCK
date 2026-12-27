package com.thock.back.payment.app.scheduler;

import com.thock.back.payment.app.PaymentRefundUseCase;
import com.thock.back.payment.out.PaymentRefundRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** 저장된 환불 요청을 처리한다. 끝나지 않은 환불은 간격을 늘려 가며 끝날 때까지 다시 시도한다. */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentRefundScheduler {
    private static final int BATCH_SIZE = 100;

    private final PaymentRefundRepository paymentRefundRepository;
    private final PaymentRefundUseCase paymentRefundUseCase;

    @Scheduled(fixedDelayString = "${payment.refund.interval-ms:5000}")
    public void processRefunds() {
        for (Long id : paymentRefundRepository.findDueIds(LocalDateTime.now(), PageRequest.of(0, BATCH_SIZE))) {
            try {
                paymentRefundUseCase.process(id);
            } catch (Exception e) {
                // 한 건이 실패해도 나머지는 계속 처리한다
                log.error("환불을 처리하지 못했습니다 - id={}", id, e);
            }
        }
    }
}

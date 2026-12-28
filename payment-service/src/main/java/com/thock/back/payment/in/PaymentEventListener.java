package com.thock.back.payment.in;

import com.thock.back.payment.app.PaymentFacade;
import com.thock.back.payment.out.event.PaymentAddBalanceLogEvent;
import com.thock.back.payment.out.event.PaymentAddPaymentLogEvent;
import com.thock.back.payment.out.event.PaymentAddRevenueLogEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 결제와 지갑 로그를 상태를 바꾼 트랜잭션 안에서 함께 저장한다.
 * 커밋한 뒤 새 트랜잭션(REQUIRES_NEW)으로 저장하면 요청 하나가 커넥션을 두 개 쓴다. 커넥션 풀 크기만큼 요청이 몰리면
 * 모두 두 번째 커넥션을 기다리다 멈추고, 로그도 저장되지 않는다.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class PaymentEventListener {
    private final PaymentFacade paymentFacade;

    @EventListener
    public void handle(PaymentAddRevenueLogEvent event) {
        log.info("Received PaymentAddRevenueLogEvent event = {}", event);
        paymentFacade.addRevenueLog(event.wallet(), event.eventType(), event.amount());
    }

    @EventListener
    public void handle(PaymentAddBalanceLogEvent event) {
        log.info("Received PaymentAddBalanceLogEvent event = {}", event);
        paymentFacade.addBalanceLog(event.wallet(), event.eventType(), event.amount());
    }

    @EventListener
    public void handle(PaymentAddPaymentLogEvent event) {
        log.info("Received PaymentAddPaymentLogEvent event = {}", event);
        paymentFacade.addPaymentLog(event.payment());
    }
}
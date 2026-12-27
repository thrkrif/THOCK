package com.thock.back.market.app.scheduler;

import com.thock.back.market.app.MarketCancelOrderPaymentUseCase;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.shared.market.domain.CancelReasonType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 기한 안에 끝나지 않은 주문을 취소한다.
 * 주문마다 트랜잭션을 따로 열어, 한 건이 실패해도 나머지는 계속 처리한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OrderTimeoutScheduler {

    private final OrderRepository orderRepository;
    private final MarketCancelOrderPaymentUseCase marketCancelOrderPaymentUseCase;

    /** 재고 예약 요청은 다시 보내는 것까지 합쳐도 몇 초 안에 끝난다. 이 시간이 지났으면 예약하다가 서버가 멈춘 것이다 */
    @Value("${market.order.stock-timeout-minutes:1}")
    private int stockTimeoutMinutes;

    @Value("${market.order.payment-timeout-minutes:15}")
    private int paymentTimeoutMinutes;

    @Scheduled(fixedDelayString = "${market.order.timeout-check-interval-ms:60000}")
    public void cancelExpiredOrders() {
        LocalDateTime now = LocalDateTime.now();
        cancelAll(orderRepository.findByStateAndCreatedAtBefore(
                OrderState.PENDING_STOCK, now.minusMinutes(stockTimeoutMinutes)), CancelReasonType.STOCK_CHECK_FAILED);
        cancelAll(orderRepository.findByStateAndRequestPaymentDateBefore(
                OrderState.PENDING_PAYMENT, now.minusMinutes(paymentTimeoutMinutes)), CancelReasonType.PAYMENT_TIMEOUT);
    }

    private void cancelAll(List<Order> expiredOrders, CancelReasonType reason) {
        for (Order order : expiredOrders) {
            try {
                marketCancelOrderPaymentUseCase.cancelBySystem(order.getOrderNumber(), reason);
                log.info("⏰ 기한이 지난 주문 취소: orderNumber={}, reason={}", order.getOrderNumber(), reason);
            } catch (OptimisticLockingFailureException e) {
                log.info("⏰ 결제나 사용자의 취소가 먼저 처리되어 넘어갑니다: orderNumber={}", order.getOrderNumber());
            } catch (Exception e) {
                log.error("⏰ 기한이 지난 주문 취소 실패: orderNumber={}", order.getOrderNumber(), e);
            }
        }
    }
}

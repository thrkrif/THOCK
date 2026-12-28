package com.thock.back.market.app;

import com.thock.back.market.app.scheduler.OrderTimeoutScheduler;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.shared.market.domain.CancelReasonType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 기한을 넘긴 주문이 실제로 취소되는지는 OrderSagaTest에서 확인한다. */
@ExtendWith(MockitoExtension.class)
class OrderTimeoutSchedulerTest {

    @InjectMocks
    private OrderTimeoutScheduler orderTimeoutScheduler;
    @Mock
    private OrderRepository orderRepository;
    @Mock
    private MarketCancelOrderPaymentUseCase cancelOrderPaymentUseCase;

    @Test
    @DisplayName("한 주문의 취소가 실패하거나 다른 요청과 겹쳐도 나머지 주문은 계속 취소한다")
    void oneFailure_doesNotStopOthers() {
        List<Order> expired = List.of(order("ORDER-1"), order("ORDER-2"), order("ORDER-3"));
        given(orderRepository.findByStateAndCreatedAtBefore(eq(OrderState.PENDING_STOCK), any())).willReturn(List.of());
        given(orderRepository.findByStateAndRequestPaymentDateBefore(eq(OrderState.PENDING_PAYMENT), any()))
                .willReturn(expired);
        willThrow(new RuntimeException("DB 오류"))
                .given(cancelOrderPaymentUseCase).cancelBySystem("ORDER-1", CancelReasonType.PAYMENT_TIMEOUT);
        willThrow(new OptimisticLockingFailureException("결제가 먼저 완료됨"))
                .given(cancelOrderPaymentUseCase).cancelBySystem("ORDER-2", CancelReasonType.PAYMENT_TIMEOUT);

        orderTimeoutScheduler.cancelExpiredOrders();

        verify(cancelOrderPaymentUseCase).cancelBySystem("ORDER-3", CancelReasonType.PAYMENT_TIMEOUT);
    }

    private Order order(String orderNumber) {
        Order order = mock(Order.class);
        given(order.getOrderNumber()).willReturn(orderNumber);
        return order;
    }
}

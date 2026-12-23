package com.thock.back.market.app;

import com.thock.back.market.app.scheduler.OrderCleanupScheduler;
import com.thock.back.market.app.scheduler.OrderCleanupWorker;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderCleanupSchedulerTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderCleanupWorker orderCleanupWorker;

    @InjectMocks
    private OrderCleanupScheduler orderCleanupScheduler;

    private Order cancelledOrder;

    @BeforeEach
    void setUp() {
        cancelledOrder = mock(Order.class);
    }

    @Test
    @DisplayName("30일 지난 CANCELLED 주문을 삭제하고 이벤트를 발행한다")
    void cleanupCancelledOrders_deletesExpiredOrdersAndPublishesEvent() {
        // given
        when(cancelledOrder.getId()).thenReturn(1L);
        when(orderRepository.findByStateAndCancelDateBefore(
                eq(OrderState.CANCELLED), any(LocalDateTime.class)))
                .thenReturn(List.of(cancelledOrder));

        // when
        orderCleanupScheduler.cleanupCancelledOrders();

        // then
        verify(orderCleanupWorker).cleanupOne(eq(1L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("삭제할 주문이 없으면 아무 작업도 하지 않는다")
    void cleanupCancelledOrders_noOrdersToDelete() {
        // given
        when(orderRepository.findByStateAndCancelDateBefore(
                eq(OrderState.CANCELLED), any(LocalDateTime.class)))
                .thenReturn(Collections.emptyList());

        // when
        orderCleanupScheduler.cleanupCancelledOrders();

        // then
        verify(orderCleanupWorker, never()).cleanupOne(any(), any());
    }

    @Test
    @DisplayName("여러 주문을 삭제할 때 각각 이벤트를 발행한다")
    void cleanupCancelledOrders_multipleOrders() {
        // given
        Order order1 = mock(Order.class);
        Order order2 = mock(Order.class);
        when(order1.getId()).thenReturn(1L);
        when(order2.getId()).thenReturn(2L);

        when(orderRepository.findByStateAndCancelDateBefore(
                eq(OrderState.CANCELLED), any(LocalDateTime.class)))
                .thenReturn(List.of(order1, order2));

        // when
        orderCleanupScheduler.cleanupCancelledOrders();

        // then
        verify(orderCleanupWorker).cleanupOne(eq(1L), any(LocalDateTime.class));
        verify(orderCleanupWorker).cleanupOne(eq(2L), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("삭제 중 예외 발생 시 다른 주문은 계속 처리한다")
    void cleanupCancelledOrders_continuesOnException() {
        // given
        Order order1 = mock(Order.class);
        Order order2 = mock(Order.class);
        when(order1.getId()).thenReturn(1L);
        when(order2.getId()).thenReturn(2L);

        when(orderRepository.findByStateAndCancelDateBefore(
                eq(OrderState.CANCELLED), any(LocalDateTime.class)))
                .thenReturn(List.of(order1, order2));

        // order1 정리 시 예외 발생
        doThrow(new RuntimeException("DB error")).when(orderCleanupWorker)
                .cleanupOne(eq(1L), any(LocalDateTime.class));

        // when
        orderCleanupScheduler.cleanupCancelledOrders();

        // then
        verify(orderCleanupWorker).cleanupOne(eq(1L), any(LocalDateTime.class));
        verify(orderCleanupWorker).cleanupOne(eq(2L), any(LocalDateTime.class));
    }
}

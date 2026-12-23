package com.thock.back.market.app.scheduler;

import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderCancelHistoryRepository;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.shared.market.dto.OrderDeleteRequestDto;
import com.thock.back.shared.market.event.MarketOrderDeletedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderCleanupWorker {

    private final OrderRepository orderRepository;
    private final OrderCancelHistoryRepository orderCancelHistoryRepository;
    private final EventPublisher eventPublisher;

    /**
     * 취소 주문 한 건을 독립적으로 정리한다.
     * 삭제 알림(outbox)과 로컬 삭제를 같은 트랜잭션에 둬서 둘 중 하나만 성공하지 않게 한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void cleanupOne(Long orderId, LocalDateTime cutoffDate) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        if (order.getState() != OrderState.CANCELLED
                || order.getCancelDate() == null
                || !order.getCancelDate().isBefore(cutoffDate)) {
            return;
        }

        eventPublisher.publish(new MarketOrderDeletedEvent(
                new OrderDeleteRequestDto(order.getOrderNumber())
        ));

        // OrderCancelHistory가 Order를 참조하므로 이력을 먼저 제거해야 FK 오류 없이 삭제된다.
        orderCancelHistoryRepository.deleteByOrderId(orderId);
        orderRepository.delete(order);
        orderRepository.flush();

        log.info("취소 주문 정리 완료: orderId={}, orderNumber={}", orderId, order.getOrderNumber());
    }
}

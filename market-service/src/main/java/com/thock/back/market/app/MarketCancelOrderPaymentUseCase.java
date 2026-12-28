package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderCancelHistory;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.out.repository.OrderCancelHistoryRepository;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.market.out.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;


@Service
@RequiredArgsConstructor
@Slf4j
public class MarketCancelOrderPaymentUseCase {
    private final OrderRepository orderRepository;
    private final OrderCancelHistoryRepository orderCancelHistoryRepository;
    private final CouponService couponService;

    @Transactional
    public void cancelOrder(Long memberId, Long orderId, CancelReasonType cancelReasonType, String cancelReasonDetail){
        Order order = getOwnedOrder(memberId, orderId);

        // 3. 도메인 메서드 호출 (이벤트 발행은 도메인이 처리)
        order.cancel(cancelReasonType, cancelReasonDetail);

        // 4. 쿠폰 복원과 취소 히스토리 저장 (각 아이템별로)
        finishCancel(order, buildUserCancelHistories(
                order,
                order.getItems(),
                cancelReasonType,
                cancelReasonDetail
        ));
    }

    /**
     * 결제하기 전의 주문을 시스템이 취소한다. 재고 부족, 예약 실패, 결제 실패, 기한 초과가 모두 여기로 온다.
     * 그 사이 결제됐거나 이미 취소된 주문은 그대로 둔다.
     */
    @Transactional
    public void cancelBySystem(String orderNumber, CancelReasonType cancelReasonType) {
        Order order = orderRepository.findByOrderNumber(orderNumber)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));
        if (!order.getState().isBeforePayment()) {
            log.info("이미 처리된 주문이라 취소하지 않습니다: orderNumber={}, state={}, reason={}",
                    orderNumber, order.getState(), cancelReasonType);
            return;
        }

        order.cancel(cancelReasonType, null);
        finishCancel(order, order.getItems().stream()
                .map(item -> OrderCancelHistory.ofSystemCancel(order, item, cancelReasonType))
                .toList());
    }

    // 부분 취소
    @Transactional
    public void cancelOrderItems(
            Long memberId,
            Long orderId,
            List<Long> orderItemIds,
            CancelReasonType cancelReasonType,
            String cancelReasonDetail)
    {
        Order order = getOwnedOrder(memberId, orderId);

        // 3. 취소할 아이템 조회 (히스토리 저장용) - 취소 대상 아이템들 미리 확보
        List<OrderItem> itemsToCancel = order.getItems().stream()
                        .filter(item -> orderItemIds.contains(item.getId()))
                        .toList();

        // 4. 도메인 메서드 호출 (도메인에서 상태 변경, 이벤트 발행)
        order.cancelItems(orderItemIds, cancelReasonType, cancelReasonDetail);

        // 5. 취소 히스토리 저장 (취소된 아이템들만). 하나씩 모두 취소했으면 쿠폰도 돌려준다
        finishCancel(order, buildUserCancelHistories(
                order,
                itemsToCancel,
                cancelReasonType,
                cancelReasonDetail
        ));
    }

    private void finishCancel(Order order, List<OrderCancelHistory> histories) {
        if (order.getState() == OrderState.CANCELLED) {
            couponService.restore(order.getBuyer().getId(), order.getCouponId(), order.getOrderNumber());
        }
        orderCancelHistoryRepository.saveAll(histories);
    }

    private Order getOwnedOrder(Long memberId, Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        if (!order.getBuyer().getId().equals(memberId)) {
            throw new CustomException(ErrorCode.ORDER_USER_FORBIDDEN);
        }
        return order;
    }

    private List<OrderCancelHistory> buildUserCancelHistories(
            Order order,
            List<OrderItem> items,
            CancelReasonType cancelReasonType,
            String cancelReasonDetail
    ) {
        return items.stream()
                .map(item -> OrderCancelHistory.ofUserCancel(order, item, cancelReasonType, cancelReasonDetail))
                .toList();
    }
}

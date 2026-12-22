package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.in.dto.res.OrderDetailResponse;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.market.shipping.out.ShipmentRepository;
import com.thock.back.market.shipping.out.ShipmentTracking;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;


@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;
    private final ShipmentRepository shipmentRepository;

    /**
     * 내 주문 목록 조회
     */
    @Transactional(readOnly = true)
    public Page<OrderDetailResponse> getMyOrders(Long memberId, Pageable pageable) {
        return orderRepository.findByBuyerId(memberId, pageable)
                .map(OrderDetailResponse::from);
    }

    /**
     * 주문 상세 조회
     */
    @Transactional(readOnly = true)
    public OrderDetailResponse getOrderDetail(Long memberId, Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        // 본인 주문인지 확인
        if (!order.getBuyer().getId().equals(memberId)) {
            throw new CustomException(ErrorCode.ORDER_USER_FORBIDDEN);
        }

        // 택배사·송장번호는 배송 테이블에 있다. 주문상품 id 로 한 번에 읽는다(배송 등록 전 상품은 null).
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();
        Map<Long, ShipmentTracking> trackings = shipmentRepository.findTrackingByOrderItemIds(itemIds).stream()
                .collect(Collectors.toMap(ShipmentTracking::orderItemId, Function.identity()));

        return OrderDetailResponse.from(order, trackings);
    }
}

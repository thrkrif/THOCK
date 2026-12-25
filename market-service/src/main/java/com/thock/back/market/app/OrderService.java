package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.in.dto.res.OrderDetailResponse;
import com.thock.back.market.in.dto.res.OrderSummaryResponse;
import com.thock.back.market.out.repository.OrderItemName;
import com.thock.back.market.out.repository.OrderItemRepository;
import com.thock.back.market.out.repository.OrderListRow;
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
    private final OrderItemRepository orderItemRepository;
    private final ShipmentRepository shipmentRepository;

    /**
     * 내 주문 목록 조회. 목록 카드에 필요한 값만 읽는다(주문상품 전체는 상세 조회에서).
     */
    @Transactional(readOnly = true)
    public Page<OrderSummaryResponse> getMyOrders(Long memberId, Pageable pageable) {
        Page<OrderListRow> orders = orderRepository.findListByBuyerId(memberId, pageable);
        if (!orders.hasContent()) {
            return orders.map(order -> OrderSummaryResponse.of(order, List.of()));
        }

        List<Long> orderIds = orders.getContent().stream().map(OrderListRow::orderId).toList();
        Map<Long, List<String>> productNames = orderItemRepository.findNamesByOrderIds(orderIds).stream()
                .collect(Collectors.groupingBy(OrderItemName::orderId,
                        Collectors.mapping(OrderItemName::productName, Collectors.toList())));

        return orders.map(order -> OrderSummaryResponse.of(order, productNames.getOrDefault(order.orderId(), List.of())));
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

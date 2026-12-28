package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.domain.*;
import com.thock.back.market.in.dto.req.OrderCreateRequest;
import com.thock.back.market.in.dto.res.OrderCreateResponse;
import com.thock.back.market.out.api.dto.ProductInfo;
import com.thock.back.market.out.api.dto.StockReservationRequest;
import com.thock.back.market.out.repository.CartRepository;
import com.thock.back.market.out.repository.MarketMemberRepository;
import com.thock.back.market.out.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 주문 생성 중 DB 작업만 담당한다.
 * 외부 API 응답을 기다리는 동안 커넥션을 점유하지 않도록, 이 클래스에서는 외부 API를 호출하지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OrderCreationTransaction {
    private final OrderRepository orderRepository;
    private final MarketMemberRepository marketMemberRepository;
    private final CartRepository cartRepository;
    private final CouponService couponService;

    /**
     * 멱등성 키로 기존 주문을 찾는다. 지갑 조회 전이라 pgAmount에는 예치금을 빼지 않은 금액이 들어 있다.
     * 아직 처리 중이거나 취소된 주문이면 결제할 수 없으므로 주문 정보 대신 오류로 알린다.
     */
    @Transactional(readOnly = true)
    public Optional<OrderCreateResponse> findExistingOrder(Long memberId, String idempotencyKey) {
        Optional<Order> existing = orderRepository.findByBuyerIdAndIdempotencyKey(memberId, idempotencyKey);
        existing.map(Order::getState).ifPresent(state -> {
            if (state == OrderState.PENDING_STOCK) {
                throw new CustomException(ErrorCode.ORDER_IN_PROGRESS);
            }
            if (state == OrderState.CANCELLED || state == OrderState.REFUNDED) {
                throw new CustomException(ErrorCode.ORDER_ALREADY_CANCELLED);
            }
        });
        return existing.map(order -> OrderCreateResponse.from(order, order.getTotalSalePrice()));
    }

    /** 외부 API를 호출하기 전에 주문 가능 여부를 확인하고, 조회할 상품 ID를 반환한다. */
    @Transactional(readOnly = true)
    public List<Long> validateAndGetProductIds(Long memberId, OrderCreateRequest request) {
        MarketMember buyer = marketMemberRepository.findById(memberId)
                .orElseThrow(() -> new CustomException(ErrorCode.CART_USER_NOT_FOUND));
        validateNoPendingOrder(memberId);

        return getSelectedCartItems(getCartByBuyer(buyer), request.cartItemIds()).stream()
                .map(CartItem::getProductId)
                .toList();
    }

    /**
     * 주문을 재고 확인 중(PENDING_STOCK)으로 저장하고, 예약할 재고를 돌려준다.
     * 외부 API를 기다리는 사이 상태가 바뀔 수 있으므로, 회원을 잠근 뒤 다시 검증한다.
     */
    @Transactional
    public StockReservationRequest saveOrder(Long memberId, OrderCreateRequest request, String idempotencyKey,
                                             Map<Long, ProductInfo> productMap) {
        MarketMember buyer = marketMemberRepository.findByIdForUpdate(memberId)
                .orElseThrow(() -> new CustomException(ErrorCode.CART_USER_NOT_FOUND));
        validateNoPendingOrder(memberId);

        List<CartItem> selectedCartItems = getSelectedCartItems(getCartByBuyer(buyer), request.cartItemIds());

        Order order = createOrderAggregate(buyer, request, idempotencyKey);
        appendOrderItems(order, selectedCartItems, productMap);

        Order savedOrder = orderRepository.saveAndFlush(order);

        if (request.couponId() != null) {
            long discount = couponService.apply(
                    buyer.getId(), request.couponId(), savedOrder.getTotalSalePrice(), savedOrder.getOrderNumber());
            savedOrder.applyCoupon(request.couponId(), discount);
        }

        return new StockReservationRequest(savedOrder.getOrderNumber(), savedOrder.getStockItems());
    }

    /** 재고를 예약한 주문의 결제를 요청한다. 그 사이 취소된 주문이면 예외가 나고, 재고는 취소할 때 보낸 이벤트가 푼다. */
    @Transactional
    public OrderCreateResponse requestPayment(String orderNumber, Long balance) {
        Order order = orderRepository.findByOrderNumber(orderNumber)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        order.requestPayment(balance);

        log.info("✅ 주문 생성 완료: orderId={}, orderNumber={}, buyerId={}, totalAmount={}, itemCount={}",
                order.getId(),
                orderNumber,
                order.getBuyer().getId(),
                order.getTotalSalePrice(),
                order.getItems().size());

        return OrderCreateResponse.from(order, Math.max(0L, order.getTotalSalePrice() - balance));
    }

    private void validateNoPendingOrder(Long memberId) {
        if (orderRepository.existsByBuyerIdAndStateIn(memberId, List.of(OrderState.PENDING_STOCK, OrderState.PENDING_PAYMENT))) {
            throw new CustomException(ErrorCode.ORDER_PENDING_EXISTS);
        }
    }

    private Cart getCartByBuyer(MarketMember buyer) {
        return cartRepository.findByBuyer(buyer)
                .orElseThrow(() -> new CustomException(ErrorCode.CART_ITEM_NOT_FOUND));
    }

    private List<CartItem> getSelectedCartItems(Cart cart, List<Long> selectedCartItemIds) {
        if (selectedCartItemIds == null || selectedCartItemIds.isEmpty()) {
            throw new CustomException(ErrorCode.ORDER_NO_ITEMS_SELECTED);
        }

        List<CartItem> selectedCartItems = cart.getItems().stream()
                .filter(item -> selectedCartItemIds.contains(item.getId()))
                .toList();

        if (selectedCartItems.isEmpty()) {
            throw new CustomException(ErrorCode.CART_EMPTY);
        }
        return selectedCartItems;
    }

    private Order createOrderAggregate(MarketMember buyer, OrderCreateRequest request, String normalizedIdempotencyKey) {
        Order order = new Order(
                buyer,
                new ShippingAddress(
                        request.zipCode(),
                        request.baseAddress(),
                        request.detailAddress()
                )
        );
        order.assignIdempotencyKey(normalizedIdempotencyKey);
        return order;
    }

    private void appendOrderItems(Order order, List<CartItem> selectedCartItems, Map<Long, ProductInfo> productMap) {
        for (CartItem cartItem : selectedCartItems) {
            ProductInfo product = productMap.get(cartItem.getProductId());

            if (product == null) {
                log.warn("상품 정보를 찾을 수 없음: productId={}", cartItem.getProductId());
                throw new CustomException(ErrorCode.CART_PRODUCT_INFO_NOT_FOUND);
            }

            if (product.getStock() < cartItem.getQuantity()) {
                throw new CustomException(
                        ErrorCode.CART_PRODUCT_OUT_OF_STOCK,
                        String.format("%s 상품의 재고가 부족합니다. (필요: %d개, 재고: %d개)",
                                product.getName(), cartItem.getQuantity(), product.getStock())
                );
            }

            order.addItem(
                    product.getSellerId(),
                    product.getId(),
                    product.getName(),
                    product.getImageUrl(),
                    product.getPrice(),
                    product.getSalePrice(),
                    cartItem.getQuantity()
            );
        }
    }
}

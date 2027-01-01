package com.thock.back.market.shipping.out;

import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.shipping.in.dto.PendingShipmentResponse;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ShippingOrderItemRepository extends JpaRepository<OrderItem, Long> {
    String PENDING = "select new com.thock.back.market.shipping.in.dto.PendingShipmentResponse(" +
            "oi.id, o.id, o.orderNumber, oi.productId, oi.productName, oi.quantity, b.name, " +
            "o.shippingAddress.zipCode, o.shippingAddress.baseAddress, o.shippingAddress.detailAddress, o.paymentDate) " +
            "from OrderItem oi join oi.order o join o.buyer b ";

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select oi from OrderItem oi join fetch oi.order o where oi.id = :id")
    Optional<OrderItem> findByIdForUpdate(@Param("id") Long id);

    // 발송할 주문상품: 송장을 등록하면 상태가 PREPARING 으로 바뀌므로, PAYMENT_COMPLETED 이면 아직 등록 전이다.
    // 먼저 주문한 상품을 먼저 보내도록 id 순으로 읽는다. 주문·구매자는 상품 1건당 1건씩이라 조인해도 행이 늘지 않는다.

    // 판매자: idx_seller_state (seller_id, state [, id]) 를 id 순서대로 읽는다
    @Query(value = PENDING + "where oi.sellerId = :sellerId and oi.state = OrderItemState.PAYMENT_COMPLETED order by oi.id",
            countQuery = "select count(oi) from OrderItem oi where oi.sellerId = :sellerId and oi.state = OrderItemState.PAYMENT_COMPLETED")
    Page<PendingShipmentResponse> findPendingBySellerId(@Param("sellerId") Long sellerId, Pageable pageable);

    // 관리자: 전체. 발송 전이면 deliveredAt 은 항상 null 이다. 조건에 함께 적어야 idx_order_items_state_delivered
    // (state, delivered_at [, id]) 를 id 순서대로 읽는다
    @Query(value = PENDING + "where oi.state = OrderItemState.PAYMENT_COMPLETED and oi.deliveredAt is null order by oi.id",
            countQuery = "select count(oi) from OrderItem oi where oi.state = OrderItemState.PAYMENT_COMPLETED and oi.deliveredAt is null")
    Page<PendingShipmentResponse> findAllPending(Pageable pageable);
}

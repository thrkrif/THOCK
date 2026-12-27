package com.thock.back.market.out.repository;

import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {
    Optional<Order> findByOrderNumber(String orderName);

    // 내 주문 목록(M2): 목록 카드에 필요한 컬럼만 페이지 크기로 끊어 읽는다. 상품명은 OrderItemRepository.findNamesByOrderIds 로 읽는다.
    // 정렬 (created_at, id) 는 idx_orders_buyer_created (buyer_id, created_at [, id]) 로 filesort 없이 처리된다.
    // o.buyer.id 는 FK(buyer_id)만 비교하므로 market_members 를 조인하지 않는다.
    @Query("select new com.thock.back.market.out.repository.OrderListRow(" +
            "o.id, o.orderNumber, o.state, o.totalSalePrice, o.createdAt) " +
            "from Order o where o.buyer.id = :buyerId")
    Page<OrderListRow> findListByBuyerId(@Param("buyerId") Long buyerId, Pageable pageable);

    // 타임아웃 스케줄러용: 재고 예약을 끝내지 못하고 남은 주문 조회
    List<Order> findByStateAndCreatedAtBefore(OrderState state, LocalDateTime before);

    // 타임아웃 스케줄러용: 결제 요청 후 N분 경과한 미결제 주문 조회
    List<Order> findByStateAndRequestPaymentDateBefore(OrderState state, LocalDateTime before);

    // 미결제 주문 존재 여부 확인 (중복 주문 방지용)
    boolean existsByBuyerIdAndStateIn(Long buyerId, Collection<OrderState> states);

    Optional<Order> findByBuyerIdAndIdempotencyKey(Long buyerId, String idempotencyKey);

    // 메트릭 수집용: 상태별 주문 수를 한 번에 집계 (값이 없는 상태는 결과에 포함되지 않음)
    @Query("select o.state as state, count(o) as count from Order o group by o.state")
    List<OrderStateCount> countGroupByState();

    interface OrderStateCount {
        OrderState getState();

        long getCount();
    }
}

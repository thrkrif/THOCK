package com.thock.back.market.out.repository;

import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {
    Optional<Order> findByOrderNumber(String orderName);

    // 내 주문 목록(M2): 주문만 페이지 크기로 끊어 읽고, 주문상품은 default_batch_fetch_size 로 한 번에 가져온다.
    // 컬렉션 fetch join 은 LIMIT 을 DB 에서 걸 수 없어(메모리 페이징) 쓰지 않는다.
    // 정렬 (created_at, id) 는 idx_orders_buyer_created (buyer_id, created_at [, id]) 로 filesort 없이 처리된다.
    // 파생 쿼리(findByBuyerId)는 market_members 를 LEFT JOIN 하므로 JPQL 로 FK(buyer_id)만 비교한다.
    @Query("select o from Order o where o.buyer.id = :buyerId")
    Page<Order> findByBuyerId(@Param("buyerId") Long buyerId, Pageable pageable);

    // 타임아웃 스케줄러용: 결제 요청 후 N분 경과한 미결제 주문 조회
    List<Order> findByStateAndRequestPaymentDateBefore(OrderState state, LocalDateTime before);

    // 미결제 주문 존재 여부 확인 (중복 주문 방지용)
    boolean existsByBuyerIdAndState(Long buyerId, OrderState state);

    Optional<Order> findByBuyerIdAndIdempotencyKey(Long buyerId, String idempotencyKey);

    // 취소 상태의 주문 며칠 지났는지 확인용 / 30일 지났을 시 배치 처리
    List<Order> findByStateAndCancelDateBefore(OrderState state, LocalDateTime before);

    // 메트릭 수집용: 상태별 주문 수를 한 번에 집계 (값이 없는 상태는 결과에 포함되지 않음)
    @Query("select o.state as state, count(o) as count from Order o group by o.state")
    List<OrderStateCount> countGroupByState();

    interface OrderStateCount {
        OrderState getState();

        long getCount();
    }
}

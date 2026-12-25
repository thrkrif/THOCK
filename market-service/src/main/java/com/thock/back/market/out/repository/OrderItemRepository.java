package com.thock.back.market.out.repository;


import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderItemState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface OrderItemRepository extends JpaRepository<OrderItem, Long> {

    /**
     * 자동 구매 확정 대상 조회
     * 배송 완료 후 N일 경과한 DELIVERED 상태 아이템
     */
    @Query("""
            select item
            from OrderItem item
            join fetch item.order
            where item.state = :state
              and item.deliveredAt < :before
            """)
    List<OrderItem> findByStateAndDeliveredAtBefore(
            @Param("state") OrderItemState state,
            @Param("before") LocalDateTime before
    );

    // 내 주문 목록(M2): 한 페이지 주문들의 상품명을 한 번에 읽는다. 주문마다 첫 행이 대표 상품이다.
    // 정렬 (order_id, id) 는 order_id 인덱스 순서와 같다.
    @Query("select new com.thock.back.market.out.repository.OrderItemName(i.order.id, i.productName) " +
            "from OrderItem i where i.order.id in :orderIds order by i.order.id, i.id")
    List<OrderItemName> findNamesByOrderIds(@Param("orderIds") Collection<Long> orderIds);
}

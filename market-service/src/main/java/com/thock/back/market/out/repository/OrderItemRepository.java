package com.thock.back.market.out.repository;


import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderItemState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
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
}

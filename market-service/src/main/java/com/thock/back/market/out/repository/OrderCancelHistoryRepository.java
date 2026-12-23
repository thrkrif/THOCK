package com.thock.back.market.out.repository;

import com.thock.back.market.domain.OrderCancelHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface OrderCancelHistoryRepository extends JpaRepository<OrderCancelHistory, Long> {
    List<OrderCancelHistory> findByOrderIdOrderByCreatedAtDesc(Long orderId);

    List<OrderCancelHistory> findByOrderItemIdOrderByCreatedAtDesc(Long orderItemId);

    @Modifying
    @Query("delete from OrderCancelHistory history where history.order.id = :orderId")
    int deleteByOrderId(@Param("orderId") Long orderId);
}

package com.thock.back.market.shipping.out;

import com.thock.back.market.shipping.domain.Shipment;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ShipmentRepository extends JpaRepository<Shipment, Long> {
    boolean existsByOrderItemId(Long orderItemId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Shipment s join fetch s.orderItem oi join fetch oi.order o where s.id = :id")
    Optional<Shipment> findByIdForUpdate(@Param("id") Long id);

    // [M4] 배송 목록은 판매자·관리자용이다. 페이지 단위로 읽고, 정렬은 Pageable 로 받는다(CreatedAtPageables: createdAt, id).
    // 주문상품·주문은 배송 1건당 1건씩인 관계라 fetch join 해도 행이 늘지 않아 DB 에서 LIMIT 으로 끊긴다.
    // count 쿼리에는 fetch join 을 쓸 수 없어 따로 적는다.
    // 구매자는 배송 목록 대신 주문 상세에서 택배사·송장번호를 본다(findTrackingByOrderItemIds).

    // 판매자: idx_shipments_seller_created (seller_id, created_at) 를 정렬 순서대로 읽는다
    @Query(value = "select s from Shipment s join fetch s.orderItem oi join fetch oi.order o where s.sellerId = :sellerId",
            countQuery = "select count(s) from Shipment s where s.sellerId = :sellerId")
    Page<Shipment> findBySellerId(@Param("sellerId") Long sellerId, Pageable pageable);

    // 관리자: 전체 배송. idx_shipments_created (created_at) 를 정렬 순서대로 읽는다
    @Query(value = "select s from Shipment s join fetch s.orderItem oi join fetch oi.order o",
            countQuery = "select count(s) from Shipment s")
    Page<Shipment> findAllWithOrder(Pageable pageable);

    // 구매자 주문 상세: 주문상품 id 로 배송을 찾는다. order_item_id 는 unique 인덱스라 건당 인덱스 1번으로 끝난다.
    @Query("select new com.thock.back.market.shipping.out.ShipmentTracking(s.orderItem.id, s.carrier, s.trackingNumber) " +
            "from Shipment s where s.orderItem.id in :orderItemIds")
    List<ShipmentTracking> findTrackingByOrderItemIds(@Param("orderItemIds") Collection<Long> orderItemIds);
}

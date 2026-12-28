package com.thock.back.product.domain.entity;

import com.thock.back.global.jpa.entity.BaseIdAndTime;
import com.thock.back.product.domain.StockReservationStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 주문 한 건이 상품 하나에 잡아 둔 재고. 해제와 구매 확정은 이 기록을 보고 처리한다. */
@Entity
@Getter
@NoArgsConstructor
@Table(name = "product_stock_reservations",
        uniqueConstraints = @UniqueConstraint(name = "uk_stock_reservations_order_product",
                columnNames = {"order_number", "product_id"}))
public class StockReservation extends BaseIdAndTime {

    @Column(nullable = false, length = 50)
    private String orderNumber;

    @Column(nullable = false)
    private Long productId;

    @Column(nullable = false)
    private Integer quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private StockReservationStatus status;

    public StockReservation(String orderNumber, Long productId, Integer quantity, StockReservationStatus status) {
        this.orderNumber = orderNumber;
        this.productId = productId;
        this.quantity = quantity;
        this.status = status;
    }

    public boolean is(StockReservationStatus status) {
        return this.status == status;
    }

    public void changeStatus(StockReservationStatus status) {
        this.status = status;
    }
}

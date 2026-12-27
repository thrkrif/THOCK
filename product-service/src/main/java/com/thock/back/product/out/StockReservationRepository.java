package com.thock.back.product.out;

import com.thock.back.product.domain.entity.StockReservation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface StockReservationRepository extends JpaRepository<StockReservation, Long> {

    List<StockReservation> findByOrderNumber(String orderNumber);
}

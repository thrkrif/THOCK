package com.thock.back.payment.out;

import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment,Long> {
    Optional<Payment> findByOrderId(String orderId);

    // 승인, 취소, 스케줄러가 같은 결제의 상태를 동시에 바꾸지 못하게 한다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.orderId = :orderId")
    Optional<Payment> findByOrderIdForUpdate(@Param("orderId") String orderId);

    List<Payment> findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAt(PaymentStatus status, LocalDateTime before);
}

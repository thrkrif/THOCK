package com.thock.back.payment.out;

import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentRefund;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, Long> {

    @Query("select coalesce(sum(r.amount), 0) from PaymentRefund r where r.payment = :payment and r.status = REQUESTED")
    long sumRequestedAmount(@Param("payment") Payment payment);

    // 같은 결제의 환불은 요청받은 순서대로 하나씩 처리한다. 함께 처리하면 PG에 남은 금액을 봐도 어느 환불이 반영됐는지 알 수 없다
    @Query("""
            select r.id from PaymentRefund r
            where r.status = REQUESTED and r.nextAttemptAt <= :now
              and not exists (select 1 from PaymentRefund earlier
                              where earlier.payment = r.payment and earlier.status = REQUESTED and earlier.id < r.id)
            order by r.nextAttemptAt
            """)
    List<Long> findDueIds(@Param("now") LocalDateTime now, Pageable pageable);

    @Query("select r from PaymentRefund r join fetch r.payment where r.id = :id")
    Optional<PaymentRefund> findWithPayment(@Param("id") Long id);
}

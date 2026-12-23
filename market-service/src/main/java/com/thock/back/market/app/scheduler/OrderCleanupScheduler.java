package com.thock.back.market.app.scheduler;

import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.out.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class OrderCleanupScheduler {

    private final OrderRepository orderRepository;
    private final OrderCleanupWorker orderCleanupWorker;

    @Value("${market.order.cleanup-retention-days:30}")
    private int cleanupRetentionDays;

    /**
     * 취소된 주문 정리 (30일 경과 후 삭제)
     * CANCELLED 상태 = 실제로 결제가 완료되지 않은 주문
     * Payment는 REQUESTED 혹은 PG_PENDING 상태로 남아있음
     */
    @Scheduled(cron = "${market.order.cleanup-cron:0 0 3 * * *}") // 기본: 매일 새벽 3시 실행
    public void cleanupCancelledOrders() {
        LocalDateTime cutoffDate = LocalDateTime.now().minusDays(cleanupRetentionDays);

        List<Order> expiredOrders = orderRepository.findByStateAndCancelDateBefore(
                OrderState.CANCELLED, cutoffDate);

        if (expiredOrders.isEmpty()) {
            return;
        }

        log.info("🗑️ 취소 주문 정리 시작: {}건", expiredOrders.size());

        int successCount = 0;
        int failCount = 0;

        for (Order order : expiredOrders) {
            try {
                orderCleanupWorker.cleanupOne(order.getId(), cutoffDate);

                successCount++;

            } catch (Exception e) {
                failCount++;
                log.error("🗑️ 주문 삭제 실패: orderId={}, error={}",
                        order.getId(), e.getMessage());
            }
        }

        log.info("🗑️ 취소 주문 정리 완료: 성공={}건, 실패={}건", successCount, failCount);
    }
}

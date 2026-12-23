package com.thock.back.market.app;

import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.market.app.scheduler.OrderCleanupWorker;
import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderCancelHistory;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.domain.ShippingAddress;
import com.thock.back.market.out.repository.OrderCancelHistoryRepository;
import com.thock.back.market.out.repository.OrderItemRepository;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.shared.market.event.MarketOrderDeletedEvent;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 취소 주문 정리 Worker 는 REQUIRES_NEW 로 동작하므로, 테스트 트랜잭션을 걸지 않고
 * 데이터를 커밋해 둔 뒤 실제 삭제(FK 순서 포함)를 확인한다.
 */
@DataJpaTest
@ActiveProfiles("test")
@Import(OrderCleanupWorker.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderCleanupWorkerTest {

    @Autowired
    private OrderCleanupWorker worker;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderItemRepository orderItemRepository;

    @Autowired
    private OrderCancelHistoryRepository orderCancelHistoryRepository;

    @Autowired
    private EntityManager em;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private EventPublisher eventPublisher;

    @AfterEach
    void tearDown() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            orderCancelHistoryRepository.deleteAll();
            orderRepository.deleteAll();
            em.flush(); // JPQL bulk delete 는 즉시 실행되므로 엔티티 삭제를 먼저 반영한다
            em.createQuery("delete from MarketMember").executeUpdate();
        });
    }

    @Test
    void 취소_이력이_있는_만료_주문은_이력과_함께_삭제하고_삭제_이벤트를_발행한다() {
        Long orderId = saveCancelledOrder(LocalDateTime.now().minusDays(31));

        worker.cleanupOne(orderId, LocalDateTime.now().minusDays(30));

        assertThat(orderRepository.findById(orderId)).isEmpty();
        assertThat(orderCancelHistoryRepository.findAll()).isEmpty();
        assertThat(orderItemRepository.findAll()).isEmpty();
        verify(eventPublisher).publish(any(MarketOrderDeletedEvent.class));
    }

    @Test
    void 보관_기간이_지나지_않은_주문은_삭제하지_않는다() {
        Long orderId = saveCancelledOrder(LocalDateTime.now().minusDays(1));

        worker.cleanupOne(orderId, LocalDateTime.now().minusDays(30));

        assertThat(orderRepository.findById(orderId)).isPresent();
        assertThat(orderCancelHistoryRepository.findAll()).hasSize(1);
        verify(eventPublisher, never()).publish(any());
    }

    private Long saveCancelledOrder(LocalDateTime cancelDate) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
            LocalDateTime now = LocalDateTime.now();
            MarketMember buyer = new MarketMember("buyer@test.com", "buyer", MemberRole.USER, MemberState.ACTIVE, 1L, now, now);
            em.persist(buyer);

            Order order = new Order(buyer, new ShippingAddress("06234", "서울시 강남구", "101호"));
            OrderItem item = order.addItem(10L, 100L, "상품", null, 1000L, 900L, 1);
            em.persist(order);

            ReflectionTestUtils.setField(order, "state", OrderState.CANCELLED);
            ReflectionTestUtils.setField(order, "cancelDate", cancelDate);
            em.persist(OrderCancelHistory.ofSystemCancel(order, item, CancelReasonType.PAYMENT_TIMEOUT));
            em.flush();
            return order.getId();
        });
    }
}

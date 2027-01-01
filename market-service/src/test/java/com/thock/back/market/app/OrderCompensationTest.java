package com.thock.back.market.app;

import com.thock.back.global.config.GlobalConfig;
import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.domain.ShippingAddress;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;

/**
 * 결제한 주문을 취소할 때 환불을 얼마나 요청하는지 확인한다. 결제하기 전의 취소는 OrderSagaTest에서 확인한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:order_compensation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({CouponService.class, MarketCancelOrderPaymentUseCase.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 요청처럼 바깥 트랜잭션 없이 실행한다
@DirtiesContext
class OrderCompensationTest {

    private static final AtomicLong MEMBER_ID = new AtomicLong();

    @Autowired
    private MarketCancelOrderPaymentUseCase cancelOrderPaymentUseCase;
    @Autowired
    private EntityManager em;
    @Autowired
    private TransactionTemplate tx;

    private final List<PaymentCancelRequestDto> refundRequests = new CopyOnWriteArrayList<>();
    private Long memberId;

    @BeforeEach
    void setUp() {
        MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
        memberId = MEMBER_ID.incrementAndGet();
        refundRequests.clear();
        EventPublisher eventPublisher = mock(EventPublisher.class);
        willAnswer(call -> {
            if (call.getArgument(0) instanceof MarketOrderPaymentRequestCanceledEvent event) {
                refundRequests.add(event.dto());
            }
            return null;
        }).given(eventPublisher).publish(any());
        ReflectionTestUtils.setField(GlobalConfig.class, "eventPublisher", eventPublisher);
    }

    @Test
    @DisplayName("[8] 가격이 같은 상품을 같은 사유로 따로 취소해도 서로 구분되는 환불 요청이 발행된다")
    void partialCancelsOfSamePrice_areDistinguishable() {
        Order order = givenPaidOrder(0L, 10_000L, 10_000L, 10_000L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));

        // payment는 값이 같은 환불 요청을 중복으로 보고 버린다
        assertThat(refundRequests).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("쿠폰을 쓴 주문은 나눠서 모두 취소해도 낸 돈까지만 환불을 요청한다")
    void partialCancelsOfCouponOrder_requestOnlyPaidAmount() {
        Order order = givenPaidOrder(1_000L, 10_000L, 10_000L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(10_000L, 9_000L);
    }

    @Test
    @DisplayName("앞선 환불이 끝난 뒤에 나머지를 취소해도 낸 돈까지만 환불을 요청한다")
    void cancelAfterRefundCompleted_requestsOnlyPaidAmount() {
        Order order = givenPaidOrder(1_000L, 10_000L, 10_000L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        assertThat(completeRefund(order)).isEqualTo(OrderState.PARTIALLY_REFUNDED);
        cancelItem(order, itemIds.get(1));

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(10_000L, 9_000L);
        assertThat(completeRefund(order)).isEqualTo(OrderState.REFUNDED);
    }

    @Test
    @DisplayName("낸 돈을 모두 돌려준 뒤에 취소하면 기다릴 환불이 없으므로 바로 환불 완료로 바꾼다")
    void cancelAfterPaidAmountRefunded_completesImmediately() {
        Order order = givenPaidOrder(1_000L, 10_000L, 500L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        completeRefund(order);
        cancelItem(order, itemIds.get(1));

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(9_500L);
        OrderState state = tx.execute(status -> em.find(Order.class, order.getId()).getState());
        assertThat(state).isEqualTo(OrderState.REFUNDED);
    }

    @Test
    @DisplayName("낸 돈을 이미 모두 돌려줬으면 환불을 더 요청하지 않고, 앞선 환불이 끝날 때 함께 환불 완료로 바꾼다")
    void cancelAfterFullyRefunded_doesNotRequestAgain() {
        Order order = givenPaidOrder(1_000L, 10_000L, 500L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));
        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(9_500L);

        assertThat(completeRefund(order)).isEqualTo(OrderState.REFUNDED);
    }

    @Test
    @DisplayName("전액 할인받아 낸 돈이 없는 주문을 취소해도, 완료 이벤트를 받을 수 있도록 환불을 요청한다")
    void cancelOfFreeOrder_requestsZeroRefund() {
        Order order = givenPaidOrder(10_000L, 10_000L);

        cancelItem(order, order.getItems().get(0).getId());

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(0L);
    }

    private Order givenPaidOrder(Long discount, Long... prices) {
        LocalDateTime now = LocalDateTime.now();
        return tx.execute(status -> {
            MarketMember buyer = new MarketMember("buyer" + memberId + "@test.com", "buyer",
                    MemberRole.USER, MemberState.ACTIVE, memberId, now, now);
            em.persist(buyer);

            Order order = new Order(buyer, new ShippingAddress("06234", "서울시 강남구", "101호"));
            long productId = 10L;
            for (Long price : prices) {
                order.addItem(2L, productId++, "키보드", null, price, price, 1);
            }
            em.persist(order);
            em.flush();
            if (discount > 0) {
                order.applyCoupon(1L, discount);
            }
            order.requestPayment(0L);
            order.completePayment();
            return order;
        });
    }

    private OrderState completeRefund(Order order) {
        return tx.execute(status -> {
            Order canceled = em.find(Order.class, order.getId());
            canceled.completeRefund();
            return canceled.getState();
        });
    }

    private void cancelItem(Order order, Long itemId) {
        cancelOrderPaymentUseCase.cancelOrderItems(
                memberId, order.getId(), List.of(itemId), CancelReasonType.CHANGE_OF_MIND, "");
    }
}

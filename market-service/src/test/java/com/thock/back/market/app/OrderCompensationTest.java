package com.thock.back.market.app;

import com.thock.back.global.config.GlobalConfig;
import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.market.app.scheduler.OrderTimeoutCancelWorker;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.coupon.domain.Coupon;
import com.thock.back.market.coupon.domain.CouponDiscountType;
import com.thock.back.market.coupon.domain.MemberCoupon;
import com.thock.back.market.coupon.domain.MemberCouponStatus;
import com.thock.back.market.domain.Cart;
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
import org.junit.jupiter.api.Disabled;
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
 * 주문 취소와 환불(보상) 문제를 재현한다. 고친 뒤의 기대 동작으로 작성했고, 고치면서 하나씩 켠다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:order_compensation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({OrderTimeoutCancelWorker.class, CouponService.class,
        MarketCompleteOrderPaymentUseCase.class, MarketCancelOrderPaymentUseCase.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 요청처럼 바깥 트랜잭션 없이 실행한다
@DirtiesContext
class OrderCompensationTest {

    private static final String ORDER_FLOW = "주문 Saga 4단계(주문 흐름 전환)에서 고치면서 켠다";
    private static final AtomicLong MEMBER_ID = new AtomicLong();

    @Autowired
    private OrderTimeoutCancelWorker orderTimeoutCancelWorker;
    @Autowired
    private MarketCompleteOrderPaymentUseCase completeOrderPaymentUseCase;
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
    @Disabled(ORDER_FLOW)
    @DisplayName("[5] 취소된 주문에 결제 완료가 도착하면 결제한 금액의 환불을 요청한다")
    void paymentCompletedAfterCancel_requestsRefund() {
        Order order = givenOrder(false, 10_000L);
        order = timeout(order);

        completeOrderPaymentUseCase.completeOrderPayment(order.getOrderNumber());

        assertThat(refundRequests).singleElement()
                .satisfies(request -> assertThat(request.amount()).isEqualTo(10_000L));
    }

    @Test
    @DisplayName("[8] 가격이 같은 상품을 같은 사유로 따로 취소해도 서로 구분되는 환불 요청이 발행된다")
    void partialCancelsOfSamePrice_areDistinguishable() {
        Order order = givenOrder(true, 10_000L, 10_000L, 10_000L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));

        // payment는 값이 같은 환불 요청을 중복으로 보고 버린다
        assertThat(refundRequests).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("쿠폰을 쓴 주문은 나눠서 모두 취소해도 낸 돈까지만 환불을 요청한다")
    void partialCancelsOfCouponOrder_requestOnlyPaidAmount() {
        Order order = givenPaidOrderWithCoupon(1_000L, 10_000L, 10_000L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(10_000L, 9_000L);
    }

    @Test
    @DisplayName("낸 돈을 이미 모두 돌려줬으면 환불을 더 요청하지 않고, 앞선 환불이 끝날 때 함께 환불 완료로 바꾼다")
    void cancelAfterFullyRefunded_doesNotRequestAgain() {
        Order order = givenPaidOrderWithCoupon(1_000L, 10_000L, 500L);
        List<Long> itemIds = order.getItems().stream().map(OrderItem::getId).toList();

        cancelItem(order, itemIds.get(0));
        cancelItem(order, itemIds.get(1));
        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(9_500L);

        OrderState state = tx.execute(status -> {
            Order canceled = em.find(Order.class, order.getId());
            canceled.completeRefund();
            return canceled.getState();
        });
        assertThat(state).isEqualTo(OrderState.REFUNDED);
    }

    @Test
    @DisplayName("전액 할인받아 낸 돈이 없는 주문을 취소해도, 완료 이벤트를 받을 수 있도록 환불을 요청한다")
    void cancelOfFreeOrder_requestsZeroRefund() {
        Order order = givenPaidOrderWithCoupon(10_000L, 10_000L);

        cancelItem(order, order.getItems().get(0).getId());

        assertThat(refundRequests).extracting(PaymentCancelRequestDto::amount).containsExactly(0L);
    }

    @Test
    @Disabled(ORDER_FLOW)
    @DisplayName("[14] 결제 기한이 지나 취소된 주문의 쿠폰은 다시 쓸 수 있다")
    void couponOfTimedOutOrder_isRestored() {
        Order order = givenOrder(false, 10_000L);
        Long memberCouponId = givenUsedCoupon(order);

        timeout(order);

        MemberCouponStatus couponStatus = tx.execute(status -> em.find(MemberCoupon.class, memberCouponId).getStatus());
        assertThat(couponStatus).isEqualTo(MemberCouponStatus.AVAILABLE);
    }

    private Order givenOrder(boolean paid, Long... prices) {
        LocalDateTime now = LocalDateTime.now();
        return tx.execute(status -> {
            MarketMember buyer = new MarketMember("buyer" + memberId + "@test.com", "buyer",
                    MemberRole.USER, MemberState.ACTIVE, memberId, now, now);
            em.persist(buyer);
            em.persist(new Cart(buyer));

            Order order = new Order(buyer, new ShippingAddress("06234", "서울시 강남구", "101호"));
            long productId = 10L;
            for (Long price : prices) {
                order.addItem(2L, productId++, "키보드", null, price, price, 1);
            }
            em.persist(order);
            em.flush();
            order.requestPayment(0L);
            if (paid) {
                order.completePayment();
            }
            return order;
        });
    }

    private Order givenPaidOrderWithCoupon(Long discount, Long... prices) {
        Long orderId = givenOrder(false, prices).getId();
        return tx.execute(status -> {
            Order order = em.find(Order.class, orderId);
            order.applyCoupon(1L, discount);
            order.completePayment();
            return order;
        });
    }

    private Long givenUsedCoupon(Order order) {
        LocalDateTime now = LocalDateTime.now();
        return tx.execute(status -> {
            Coupon coupon = new Coupon("SAGA-" + memberId, "쿠폰", CouponDiscountType.FIXED, 1_000L, 0L, null,
                    10, now.minusDays(1), now.plusDays(1));
            em.persist(coupon);
            MemberCoupon memberCoupon = new MemberCoupon(memberId, coupon);
            memberCoupon.use(order.getOrderNumber());
            em.persist(memberCoupon);
            em.find(Order.class, order.getId()).applyCoupon(coupon.getId(), 1_000L);
            return memberCoupon.getId();
        });
    }

    private Order timeout(Order order) {
        orderTimeoutCancelWorker.cancelOne(order.getId());
        return tx.execute(status -> em.find(Order.class, order.getId()));
    }

    private void cancelItem(Order order, Long itemId) {
        cancelOrderPaymentUseCase.cancelOrderItems(
                memberId, order.getId(), List.of(itemId), CancelReasonType.CHANGE_OF_MIND, "");
    }
}

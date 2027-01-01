package com.thock.back.market.app;

import com.thock.back.global.config.GlobalConfig;
import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.app.scheduler.OrderTimeoutScheduler;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.coupon.domain.Coupon;
import com.thock.back.market.coupon.domain.CouponDiscountType;
import com.thock.back.market.coupon.domain.MemberCoupon;
import com.thock.back.market.coupon.domain.MemberCouponStatus;
import com.thock.back.market.domain.Cart;
import com.thock.back.market.domain.CartItem;
import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderCancelHistory;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.OrderItemState;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.in.dto.req.OrderCreateRequest;
import com.thock.back.market.in.dto.res.OrderCreateResponse;
import com.thock.back.market.out.api.dto.ProductInfo;
import com.thock.back.market.out.api.dto.StockReservationRequest;
import com.thock.back.market.out.api.dto.StockReservationResult;
import com.thock.back.market.out.api.dto.WalletInfo;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.shared.market.domain.StockEventType;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import com.thock.back.shared.market.event.MarketOrderBeforePaymentCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestedEvent;
import com.thock.back.shared.market.event.MarketOrderSettlementEvent;
import com.thock.back.shared.market.event.MarketOrderStockChangedEvent;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import com.thock.back.shared.settlement.dto.SettlementOrderItemDto;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

/**
 * 주문 Saga의 흐름과 보상을 확인한다. 외부 API와 이벤트 발행만 가짜고, DB와 트랜잭션은 실제로 동작한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:order_saga;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({MarketCreateOrderUseCase.class, OrderCreationTransaction.class, MarketCancelOrderPaymentUseCase.class,
        MarketCompleteOrderPaymentUseCase.class, MarketCompleteRefundUseCase.class, CouponService.class,
        OrderTimeoutScheduler.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 요청처럼 바깥 트랜잭션 없이 실행한다
@DirtiesContext
class OrderSagaTest {

    private static final Long MEMBER_ID = 1L;
    private static final Long KEYBOARD = 10L;
    private static final Long KEYCAP = 11L;
    private static final List<StockOrderItemDto> ORDERED_STOCK =
            List.of(new StockOrderItemDto(KEYBOARD, 2), new StockOrderItemDto(KEYCAP, 1));

    @Autowired
    private MarketCreateOrderUseCase createOrderUseCase;
    @Autowired
    private MarketCancelOrderPaymentUseCase cancelOrderPaymentUseCase;
    @Autowired
    private MarketCompleteOrderPaymentUseCase completeOrderPaymentUseCase;
    @Autowired
    private MarketCompleteRefundUseCase completeRefundUseCase;
    @Autowired
    private OrderTimeoutScheduler orderTimeoutScheduler;
    @Autowired
    private EntityManager em;
    @Autowired
    private TransactionTemplate tx;
    @MockitoBean
    private MarketSupport marketSupport;

    private final List<Object> events = new CopyOnWriteArrayList<>();
    private OrderCreateRequest request;
    private Long memberCouponId;

    @BeforeEach
    void setUp() {
        MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
        events.clear();
        EventPublisher eventPublisher = mock(EventPublisher.class);
        willAnswer(call -> events.add(call.getArgument(0))).given(eventPublisher).publish(any());
        ReflectionTestUtils.setField(GlobalConfig.class, "eventPublisher", eventPublisher);

        tx.executeWithoutResult(status -> {
            for (String entity : List.of("OrderCancelHistory", "OrderItem", "Order", "CartItem", "Cart",
                    "MemberCoupon", "Coupon", "MarketMember")) {
                em.createQuery("delete from " + entity).executeUpdate();
            }
            LocalDateTime now = LocalDateTime.now();
            MarketMember buyer = new MarketMember("buyer@test.com", "buyer",
                    MemberRole.USER, MemberState.ACTIVE, MEMBER_ID, now, now);
            em.persist(buyer);
            Cart cart = new Cart(buyer);
            cart.addItem(KEYBOARD, 2);
            cart.addItem(KEYCAP, 1);
            em.persist(cart);
            Coupon coupon = new Coupon("SAGA", "쿠폰", CouponDiscountType.FIXED, 1_000L, 0L, null,
                    10, now.minusDays(1), now.plusDays(1));
            em.persist(coupon);
            MemberCoupon memberCoupon = new MemberCoupon(MEMBER_ID, coupon);
            em.persist(memberCoupon);
            em.flush();
            memberCouponId = memberCoupon.getId();
            request = new OrderCreateRequest(cart.getItems().stream().map(CartItem::getId).toList(),
                    "06234", "서울시 강남구", "101호", coupon.getId());
        });

        given(marketSupport.getProducts(any())).willReturn(List.of(
                new ProductInfo(KEYBOARD, 2L, "키보드", null, 10_000L, 10_000L, 10, "ON_SALE"),
                new ProductInfo(KEYCAP, 2L, "키캡", null, 10_000L, 10_000L, 10, "ON_SALE")));
        given(marketSupport.getWallet(MEMBER_ID)).willReturn(new WalletInfo(0L));
        given(marketSupport.reserveStock(any())).willReturn(new StockReservationResult(true, List.of()));
    }

    // ---------------------------------------------------------------- 정상 흐름

    @Test
    @DisplayName("[1] 주문을 저장하고 재고를 예약한 뒤에만 결제를 요청한다")
    void paymentIsRequestedOnlyAfterStockIsReserved() {
        given(marketSupport.reserveStock(any())).willAnswer(call -> {
            StockReservationRequest reservation = call.getArgument(0);
            assertThat(reservation).isEqualTo(new StockReservationRequest(order().getOrderNumber(), ORDERED_STOCK));
            assertThat(order().getState()).isEqualTo(OrderState.PENDING_STOCK);
            assertThat(couponStatus()).isEqualTo(MemberCouponStatus.USED);
            assertThat(events).as("예약하기 전에 보낸 이벤트").isEmpty();
            return new StockReservationResult(true, List.of());
        });

        OrderCreateResponse response = createOrder("key-1");

        assertThat(response.state()).isEqualTo(OrderState.PENDING_PAYMENT);
        assertThat(response.pgAmount()).isEqualTo(29_000L);
        assertThat(events).singleElement().isInstanceOfSatisfying(MarketOrderPaymentRequestedEvent.class,
                event -> assertThat(event.pgAmount()).isEqualTo(29_000L));
    }

    @Test
    @DisplayName("결제가 끝나도 재고 이벤트를 보내지 않는다. 재고는 결제하기 전에 이미 예약했다")
    void completedPayment_doesNotTouchStock() {
        createOrder("key-1");

        completePayment();

        assertThat(order().getState()).isEqualTo(OrderState.PAYMENT_COMPLETED);
        assertThat(stockEvents()).isEmpty();
        assertThat(settlementTypes()).containsExactly("PAYMENT_COMPLETED", "PAYMENT_COMPLETED");
        assertThat(cartSize()).isZero();
    }

    // ---------------------------------------------------------------- 결제 전 보상

    @Test
    @DisplayName("[1] 재고가 부족하면 결제를 요청하지 않고 주문을 취소한다")
    void outOfStock_cancelsOrderBeforePayment() {
        given(marketSupport.reserveStock(any())).willReturn(new StockReservationResult(false, List.of(KEYCAP)));

        assertThatThrownBy(() -> createOrder("key-1"))
                .isInstanceOfSatisfying(CustomException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CART_PRODUCT_OUT_OF_STOCK);
                    assertThat(e.getMessage()).isEqualTo("키캡 상품의 재고가 부족합니다.");
                });

        assertCompensated(CancelReasonType.OUT_OF_STOCK);
        assertThat(events).as("재고 해제 말고는 보낸 이벤트가 없다").hasSize(1);
    }

    @Test
    @DisplayName("예약 응답을 받지 못하면, 예약됐을 수 있으므로 주문을 취소하고 재고 해제를 요청한다")
    void unknownReservationResult_cancelsOrder() {
        willThrow(new RuntimeException("Read timed out")).given(marketSupport).reserveStock(any());

        assertFails(ErrorCode.SERVICE_UNAVAILABLE, () -> createOrder("key-1"));

        assertCompensated(CancelReasonType.STOCK_CHECK_FAILED);
    }

    @Test
    @DisplayName("재고를 예약하다가 서버가 멈춘 주문은 1분이 지나면 취소한다")
    void crashWhileReserving_isCanceledAfterOneMinute() {
        crashWhileReserving();

        orderTimeoutScheduler.cancelExpiredOrders();
        assertThat(order().getState()).as("아직 1분이 지나지 않았다").isEqualTo(OrderState.PENDING_STOCK);

        passTime("createdAt", 2);
        orderTimeoutScheduler.cancelExpiredOrders();

        assertCompensated(CancelReasonType.STOCK_CHECK_FAILED);
    }

    @Test
    @DisplayName("[14] 5분 안에 결제하지 않은 주문은 취소하고 재고, 쿠폰, 결제 요청을 되돌린다")
    void unpaidOrder_isCanceledAfterDeadline() {
        createOrder("key-1");

        passTime("requestPaymentDate", 4);
        orderTimeoutScheduler.cancelExpiredOrders();
        assertThat(order().getState()).as("아직 5분이 지나지 않았다").isEqualTo(OrderState.PENDING_PAYMENT);

        passTime("requestPaymentDate", 6);
        orderTimeoutScheduler.cancelExpiredOrders();

        assertCompensated(CancelReasonType.PAYMENT_TIMEOUT);
        assertThat(events).hasAtLeastOneElementOfType(MarketOrderBeforePaymentCanceledEvent.class);
    }

    @Test
    @DisplayName("재고를 예약하는 사이 사용자가 취소한 주문은 결제를 요청하지 않는다")
    void userCancelWhileReserving_doesNotRequestPayment() {
        given(marketSupport.reserveStock(any())).willAnswer(call -> {
            cancelOrderPaymentUseCase.cancelOrder(MEMBER_ID, order().getId(), CancelReasonType.CHANGE_OF_MIND, null);
            return new StockReservationResult(true, List.of());
        });

        assertFails(ErrorCode.ORDER_INVALID_STATE, () -> createOrder("key-1"));

        assertThat(order().getState()).isEqualTo(OrderState.CANCELLED);
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.AVAILABLE);
        assertThat(events).as("재고 해제만 요청한다").singleElement().isInstanceOf(MarketOrderStockChangedEvent.class);
    }

    @Test
    @DisplayName("재고 해제가 예약보다 먼저 처리되면, 재고 부족이 아니라 취소된 주문이라고 알린다")
    void reservationRefusedForCanceledOrder_isReportedAsCanceled() {
        given(marketSupport.reserveStock(any())).willReturn(new StockReservationResult(false, List.of()));

        assertFails(ErrorCode.ORDER_ALREADY_CANCELLED, () -> createOrder("key-1"));
    }

    @Test
    @DisplayName("결제하기 전에는 상품 일부만 취소할 수 없고, 모두 선택하면 전체 취소와 똑같이 되돌린다")
    void partialCancelBeforePayment_isAllowedOnlyForAllItems() {
        createOrder("key-1");
        List<Long> itemIds = order().getItems().stream().map(OrderItem::getId).toList();
        Long first = itemIds.get(0);

        assertFails(ErrorCode.ORDER_PARTIAL_CANCEL_NOT_ALLOWED, () -> cancelItems(List.of(first)));
        assertFails(ErrorCode.ORDER_PARTIAL_CANCEL_NOT_ALLOWED, () -> cancelItems(List.of(first, first)));
        assertThat(order().getState()).isEqualTo(OrderState.PENDING_PAYMENT);

        cancelItems(itemIds);

        assertThat(order().getState()).isEqualTo(OrderState.CANCELLED);
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.AVAILABLE);
        assertThat(stockEvents()).singleElement()
                .satisfies(event -> assertThat(event.eventType()).isEqualTo(StockEventType.RELEASE));
        assertThat(events).hasAtLeastOneElementOfType(MarketOrderBeforePaymentCanceledEvent.class);
    }

    // ---------------------------------------------------------------- 결제와 취소가 겹칠 때

    @Test
    @DisplayName("[5] 취소된 주문의 결제가 완료되면 한 번만 환불을 요청하고, 환불이 끝나면 환불 완료가 된다")
    void paymentCompletedAfterCancel_isRefundedOnce() {
        createOrder("key-1");
        cancelBySystem(CancelReasonType.PAYMENT_TIMEOUT);
        events.clear();

        completePayment();
        completePayment();

        assertThat(eventsOf(MarketOrderPaymentRequestCanceledEvent.class)).singleElement()
                .satisfies(event -> assertThat(event.dto().amount()).isEqualTo(29_000L));
        assertThat(settlementTypes()).containsExactly("PAYMENT_COMPLETED", "PAYMENT_COMPLETED");
        assertThat(cartSize()).as("사지 못한 상품은 장바구니에 남는다").isEqualTo(2);

        events.clear();
        completeRefundUseCase.completeRefund(order().getOrderNumber());

        assertThat(order().getState()).isEqualTo(OrderState.REFUNDED);
        assertThat(settlementTypes()).containsExactly("REFUND_COMPLETED", "REFUND_COMPLETED");
    }

    @Test
    @DisplayName("이미 결제된 주문은 기한 초과나 결제 실패로 취소하지 않는다")
    void paidOrder_isNotCanceledBySystem() {
        createOrder("key-1");
        completePayment();
        events.clear();

        cancelBySystem(CancelReasonType.PAYMENT_TIMEOUT);

        assertThat(order().getState()).isEqualTo(OrderState.PAYMENT_COMPLETED);
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.USED);
        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("결제한 주문을 취소하면 환불이 끝난 뒤에 재고를 풀고, 하나씩 모두 취소해도 쿠폰을 돌려준다")
    void paidOrderCanceledOneByOne_restoresCouponAndReleasesStockAfterRefund() {
        createOrder("key-1");
        completePayment();
        for (OrderItem item : order().getItems()) {
            cancelItems(List.of(item.getId()));
        }

        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.AVAILABLE);
        assertThat(stockEvents()).as("환불이 끝나기 전").isEmpty();

        completeRefundUseCase.completeRefund(order().getOrderNumber());

        assertThat(stockEvents()).singleElement().satisfies(event -> {
            assertThat(event.eventType()).isEqualTo(StockEventType.RELEASE);
            assertThat(event.items()).isEqualTo(ORDERED_STOCK);
        });
    }

    @Test
    @DisplayName("[#62] 일부만 환불하면 나머지 상품은 그대로 두고, 나중에 취소하면 그 상품만 환불하고 쿠폰을 돌려준다")
    void refundOfSomeItems_keepsOthersAndAllowsLaterCancel() {
        createOrder("key-1");
        completePayment();
        List<Long> itemIds = order().getItems().stream().map(OrderItem::getId).toList();
        events.clear();

        cancelItems(List.of(itemIds.get(0)));
        completeRefund();
        completeRefund();

        assertThat(order().getState()).isEqualTo(OrderState.PARTIALLY_REFUNDED);
        assertThat(itemStates()).containsExactly(OrderItemState.REFUNDED, OrderItemState.PAYMENT_COMPLETED);
        assertThat(settlementTypes()).as("중복 이벤트는 무시하고 나머지 상품은 정산하지 않는다").containsExactly("REFUND_COMPLETED");
        assertThat(stockEvents()).containsExactly(release(new StockOrderItemDto(KEYBOARD, 2)));
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.USED);

        events.clear();
        cancelItems(List.of(itemIds.get(1)));
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.AVAILABLE);
        completeRefund();

        assertThat(order().getState()).isEqualTo(OrderState.REFUNDED);
        assertThat(settlementTypes()).as("먼저 환불한 상품은 다시 보내지 않는다").containsExactly("REFUND_COMPLETED");
        assertThat(stockEvents()).containsExactly(release(new StockOrderItemDto(KEYCAP, 1)));
    }

    @Test
    @DisplayName("[#62] 부분 환불된 주문에서 같은 상품의 취소와 구매 확정이 겹치면 하나만 성공한다")
    void cancelAndConfirmOfSameItem_onlyOneSucceeds() {
        createOrder("key-1");
        completePayment();
        List<Long> itemIds = order().getItems().stream().map(OrderItem::getId).toList();
        cancelItems(List.of(itemIds.get(0)));
        completeRefund();
        tx.executeWithoutResult(status -> em.createQuery("update OrderItem i set i.state = :state where i.id = :id")
                .setParameter("state", OrderItemState.DELIVERED).setParameter("id", itemIds.get(1)).executeUpdate());

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            Order order = em.find(Order.class, orderId());
            order.confirmItems(List.of(itemIds.get(1)));
            // 확정을 저장하기 전에 다른 요청이 먼저 취소한다
            CompletableFuture.runAsync(() -> cancelItems(List.of(itemIds.get(1)))).join();
        })).isInstanceOf(OptimisticLockingFailureException.class);

        assertThat(itemStates()).containsExactly(OrderItemState.REFUNDED, OrderItemState.CANCELLED);
    }

    @Test
    @DisplayName("[#62] 부분 환불된 주문에서 취소와 구매 확정이 겹치면, 먼저 저장된 구매 확정을 취소가 덮어쓰지 않는다")
    void confirmBeforeCancelCommits_isNotOverwritten() {
        createOrder("key-1");
        completePayment();
        List<Long> itemIds = order().getItems().stream().map(OrderItem::getId).toList();
        cancelItems(List.of(itemIds.get(0)));
        completeRefund();
        tx.executeWithoutResult(status -> em.createQuery("update OrderItem i set i.state = :state where i.id = :id")
                .setParameter("state", OrderItemState.DELIVERED).setParameter("id", itemIds.get(1)).executeUpdate());

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            em.find(Order.class, orderId()).cancelItems(List.of(itemIds.get(1)), CancelReasonType.CHANGE_OF_MIND, null);
            CompletableFuture.runAsync(() -> tx.executeWithoutResult(inner ->
                    em.find(Order.class, orderId()).confirmItems(List.of(itemIds.get(1))))).join();
        })).isInstanceOf(OptimisticLockingFailureException.class);

        assertThat(itemStates()).containsExactly(OrderItemState.REFUNDED, OrderItemState.CONFIRMED);
    }

    // ---------------------------------------------------------------- 다시 요청할 때

    @Test
    @DisplayName("같은 멱등성 키로 다시 요청하면 결제할 수 있는 주문만 돌려준다")
    void sameIdempotencyKey_answersByOrderState() {
        crashWhileReserving();
        assertFails(ErrorCode.ORDER_IN_PROGRESS, this::findExistingOrder);

        cancelBySystem(CancelReasonType.STOCK_CHECK_FAILED);
        assertFails(ErrorCode.ORDER_ALREADY_CANCELLED, this::findExistingOrder);

        OrderCreateResponse created = createOrder("key-2");
        assertThat(createOrderUseCase.findExistingOrderByIdempotencyKey(MEMBER_ID, "key-2").orderId())
                .isEqualTo(created.orderId());
    }

    @Test
    @DisplayName("재고를 확인하고 있는 주문이 있으면 새 주문을 만들 수 없다")
    void pendingStockOrder_blocksNewOrder() {
        crashWhileReserving();

        assertFails(ErrorCode.ORDER_PENDING_EXISTS, () -> createOrder("key-2"));
    }

    // ---------------------------------------------------------------- 준비와 확인

    private OrderCreateResponse createOrder(String idempotencyKey) {
        return createOrderUseCase.createOrder(MEMBER_ID, request, idempotencyKey);
    }

    private void crashWhileReserving() {
        willThrow(new Error("서버 종료")).willReturn(new StockReservationResult(true, List.of()))
                .given(marketSupport).reserveStock(any());
        assertThatThrownBy(() -> createOrder("key-1")).isInstanceOf(Error.class);
    }

    private void findExistingOrder() {
        createOrderUseCase.findExistingOrderByIdempotencyKey(MEMBER_ID, "key-1");
    }

    private void cancelBySystem(CancelReasonType reason) {
        cancelOrderPaymentUseCase.cancelBySystem(order().getOrderNumber(), reason);
    }

    private void cancelItems(List<Long> itemIds) {
        cancelOrderPaymentUseCase.cancelOrderItems(
                MEMBER_ID, order().getId(), itemIds, CancelReasonType.CHANGE_OF_MIND, null);
    }

    private void completeRefund() {
        completeRefundUseCase.completeRefund(order().getOrderNumber());
    }

    private void completePayment() {
        completeOrderPaymentUseCase.completeOrderPayment(order().getOrderNumber());
    }

    private void passTime(String field, int minutes) {
        tx.executeWithoutResult(status -> em.createQuery("update Order o set o." + field + " = :time")
                .setParameter("time", LocalDateTime.now().minusMinutes(minutes)).executeUpdate());
    }

    /** 결제하기 전에 취소되어 재고와 쿠폰이 돌아오고 이력이 남았는지 확인한다 */
    private void assertCompensated(CancelReasonType reason) {
        Order order = order();
        assertThat(order.getState()).isEqualTo(OrderState.CANCELLED);
        assertThat(couponStatus()).isEqualTo(MemberCouponStatus.AVAILABLE);
        assertThat(stockEvents()).containsExactly(
                new MarketOrderStockChangedEvent(order.getOrderNumber(), StockEventType.RELEASE, ORDERED_STOCK));
        List<OrderCancelHistory> histories = tx.execute(status ->
                em.createQuery("select h from OrderCancelHistory h", OrderCancelHistory.class).getResultList());
        assertThat(histories).hasSize(2).allSatisfy(history -> {
            assertThat(history.getCancelReasonType()).isEqualTo(reason);
            assertThat(history.getCancelledBy()).isEqualTo(OrderCancelHistory.CancelledBy.SYSTEM);
        });
    }

    private void assertFails(ErrorCode expected, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(CustomException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    /** 가장 최근에 만든 주문 */
    private Order order() {
        return tx.execute(status -> em.createQuery(
                "select o from Order o join fetch o.items order by o.id desc", Order.class).getResultList().get(0));
    }

    private Long orderId() {
        return em.createQuery("select max(o.id) from Order o", Long.class).getSingleResult();
    }

    private List<OrderItemState> itemStates() {
        return order().getItems().stream().map(OrderItem::getState).toList();
    }

    private MarketOrderStockChangedEvent release(StockOrderItemDto item) {
        return new MarketOrderStockChangedEvent(order().getOrderNumber(), StockEventType.RELEASE, List.of(item));
    }

    private MemberCouponStatus couponStatus() {
        return tx.execute(status -> em.find(MemberCoupon.class, memberCouponId).getStatus());
    }

    private int cartSize() {
        return tx.execute(status -> em.createQuery("select i from CartItem i").getResultList().size());
    }

    private List<MarketOrderStockChangedEvent> stockEvents() {
        return eventsOf(MarketOrderStockChangedEvent.class);
    }

    private List<String> settlementTypes() {
        return eventsOf(MarketOrderSettlementEvent.class).stream()
                .flatMap(event -> event.items().stream()).map(SettlementOrderItemDto::eventType).toList();
    }

    private <T> List<T> eventsOf(Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }
}

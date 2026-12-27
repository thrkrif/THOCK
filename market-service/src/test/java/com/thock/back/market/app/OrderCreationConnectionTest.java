package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.global.config.GlobalConfig;
import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.market.coupon.app.CouponService;
import com.thock.back.market.domain.Cart;
import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderState;
import com.thock.back.market.in.dto.req.OrderCreateRequest;
import com.thock.back.market.in.dto.res.OrderCreateResponse;
import com.thock.back.market.out.api.dto.ProductInfo;
import com.thock.back.market.out.api.dto.StockReservationResult;
import com.thock.back.market.out.api.dto.WalletInfo;
import com.thock.back.market.out.repository.OrderRepository;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import com.zaxxer.hikari.HikariDataSource;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;

@DataJpaTest(properties = "spring.datasource.url=jdbc:h2:mem:order_creation_connection;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({MarketCreateOrderUseCase.class, OrderCreationTransaction.class, MarketCancelOrderPaymentUseCase.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 요청처럼 바깥 트랜잭션 없이 실행한다
@DirtiesContext
class OrderCreationConnectionTest {

    private static final Long MEMBER_ID = 1L;
    private static final Long PRODUCT_ID = 10L;

    @Autowired
    private MarketCreateOrderUseCase useCase;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private EntityManager em;
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private DataSource dataSource;

    @MockitoBean
    private MarketSupport marketSupport;
    @MockitoBean
    private CouponService couponService;

    private Long cartItemId;
    private int apiCalls;

    @BeforeEach
    void setUp() {
        MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
        apiCalls = 0;
        ReflectionTestUtils.setField(GlobalConfig.class, "eventPublisher", mock(EventPublisher.class));
        cartItemId = tx.execute(status -> {
            em.createQuery("select o from Order o", Order.class)
                    .getResultList().forEach(em::remove);
            em.createQuery("select c from Cart c", Cart.class).getResultList().forEach(em::remove);
            em.flush();
            em.createQuery("delete from MarketMember").executeUpdate();
            em.clear();

            LocalDateTime now = LocalDateTime.now();
            MarketMember buyer = new MarketMember("buyer@test.com", "buyer",
                    MemberRole.USER, MemberState.ACTIVE, MEMBER_ID, now, now);
            em.persist(buyer);
            Cart cart = new Cart(buyer);
            cart.addItem(PRODUCT_ID, 2);
            em.persist(cart);
            em.flush();
            return cart.getItems().get(0).getId();
        });

        given(marketSupport.getProducts(any())).willAnswer(call -> {
            assertNoConnectionHeld();
            return List.of(new ProductInfo(PRODUCT_ID, 2L, "키보드", null, 50_000L, 40_000L, 10, "ON_SALE"));
        });
        given(marketSupport.getWallet(MEMBER_ID)).willAnswer(call -> {
            assertNoConnectionHeld();
            return new WalletInfo(30_000L);
        });
        given(marketSupport.reserveStock(any())).willAnswer(call -> {
            assertNoConnectionHeld();
            return new StockReservationResult(true, List.of());
        });
    }

    @Test
    @DisplayName("주문 생성 중 외부 API를 호출하는 동안에는 트랜잭션과 커넥션을 점유하지 않는다")
    void createOrder_doesNotHoldConnectionDuringExternalApiCalls() {
        OrderCreateResponse response = useCase.createOrder(MEMBER_ID, request(), "key-1");

        assertThat(apiCalls).isEqualTo(3);
        assertThat(response.totalSalePrice()).isEqualTo(80_000L);
        assertThat(response.pgAmount()).isEqualTo(50_000L);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 멱등성 키로 재요청하면 커넥션을 점유하지 않고 지갑을 조회해 기존 주문을 반환한다")
    void findExistingOrder_doesNotHoldConnectionDuringWalletCall() {
        OrderCreateResponse created = useCase.createOrder(MEMBER_ID, request(), "key-1");
        apiCalls = 0;

        OrderCreateResponse existing = useCase.findExistingOrderByIdempotencyKey(MEMBER_ID, "key-1");

        assertThat(apiCalls).isEqualTo(1);
        assertThat(existing.orderId()).isEqualTo(created.orderId());
        assertThat(existing.pgAmount()).isEqualTo(50_000L);
    }

    @Test
    @DisplayName("외부 API를 기다리는 사이 다른 주문이 생기면 저장 단계에서 다시 검증해 차단한다")
    void createOrder_revalidatesPendingOrderAfterExternalApiCalls() {
        willAnswer(call -> {
            // 첫 번째 요청이 지갑 응답을 기다리는 사이에 두 번째 요청이 먼저 주문을 만든다
            if (apiCalls++ == 1) {
                useCase.createOrder(MEMBER_ID, request(), "other-key");
            }
            return new WalletInfo(0L);
        }).given(marketSupport).getWallet(MEMBER_ID);

        assertThatThrownBy(() -> useCase.createOrder(MEMBER_ID, request(), "key-1"))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ORDER_PENDING_EXISTS));

        assertThat(orderRepository.findAll()).singleElement()
                .satisfies(order -> assertThat(order.getState()).isEqualTo(OrderState.PENDING_PAYMENT));
    }

    private OrderCreateRequest request() {
        return new OrderCreateRequest(List.of(cartItemId), "06234", "서울시 강남구", "101호");
    }

    private void assertNoConnectionHeld() throws SQLException {
        apiCalls++;
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections()).isZero();
    }
}

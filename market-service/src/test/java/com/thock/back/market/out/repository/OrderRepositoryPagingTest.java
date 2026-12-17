package com.thock.back.market.out.repository;

import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.ShippingAddress;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [M2] 내 주문 목록 페이징: 주문은 DB 에서 LIMIT 으로 끊고, 주문상품은 batch fetch 로 한 번에 가져오는지 확인한다.
 */
@DataJpaTest(properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.default_batch_fetch_size=100"
})
@ActiveProfiles("test")
class OrderRepositoryPagingTest {

    private static final int ORDER_COUNT = 23;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private EntityManager em;

    private Long buyerId;

    @BeforeEach
    void setUp() {
        MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
        LocalDateTime now = LocalDateTime.now();
        MarketMember buyer = new MarketMember("buyer@test.com", "buyer", MemberRole.USER, MemberState.ACTIVE, 1L, now, now);
        MarketMember other = new MarketMember("other@test.com", "other", MemberRole.USER, MemberState.ACTIVE, 2L, now, now);
        em.persist(buyer);
        em.persist(other);

        ShippingAddress address = new ShippingAddress("06234", "서울시 강남구", "101호");
        for (int i = 0; i < ORDER_COUNT; i++) {
            Order order = new Order(buyer, address);
            order.addItem(10L, 100L + i, "상품" + i, null, 1000L, 900L, 1);
            order.addItem(10L, 200L + i, "상품B" + i, null, 2000L, 1800L, 1);
            em.persist(order); // items 는 cascade PERSIST
        }
        Order otherOrder = new Order(other, address);
        em.persist(otherOrder);

        em.flush();
        em.clear();
        buyerId = buyer.getId();
    }

    @Test
    void 주문은_페이지_크기만큼만_읽고_주문상품은_한_번에_가져온다() {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        Page<Order> page = orderRepository.findByBuyerId(buyerId,
                PageRequest.of(1, 10, Sort.by(Sort.Direction.DESC, "createdAt", "id")));
        page.getContent().forEach(order -> order.getItems().size());

        assertThat(page.getContent()).hasSize(10);
        assertThat(page.getTotalElements()).isEqualTo(ORDER_COUNT);
        assertThat(page.getTotalPages()).isEqualTo(3);
        assertThat(page.getContent()).allSatisfy(order -> assertThat(order.getItems()).hasSize(2));
        // 주문 목록 1 + count 1 + 주문상품 IN 조회 1 (주문 수만큼 늘어나지 않는다)
        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
    }

    @Test
    void 최신순으로_정렬되고_다른_구매자의_주문은_섞이지_않는다() {
        Page<Order> desc = orderRepository.findByBuyerId(buyerId,
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "createdAt", "id")));

        assertThat(desc.getContent()).hasSize(ORDER_COUNT);
        assertThat(desc.getContent()).allSatisfy(order -> assertThat(order.getBuyer().getId()).isEqualTo(buyerId));
        assertThat(desc.getContent())
                .extracting(Order::getId)
                .isSortedAccordingTo((a, b) -> Long.compare(b, a));
    }
}

package com.thock.back.market.shipping.out;

import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.ShippingAddress;
import com.thock.back.market.shipping.domain.Shipment;
import com.thock.back.market.shipping.in.dto.ShipmentResponse;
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
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [M4] 판매자·관리자 배송 목록 페이징: 배송은 DB 에서 LIMIT 으로 끊고, 주문상품·주문은 fetch join 으로 같은 쿼리에서 읽는지 확인한다.
 * (요청당 쿼리 = 목록 1 + count 1. 응답 변환 중 지연 로딩이 없어야 한다)
 * 구매자는 배송 목록 대신 주문 상세에서 택배사·송장번호를 본다(주문상품 id 로 1 쿼리).
 */
@DataJpaTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class ShipmentRepositoryPagingTest {

    private static final long SELLER_ID = 10L;
    private static final long OTHER_SELLER_ID = 20L;
    private static final int SELLER_SHIPMENTS = 23;
    private static final int OTHER_SHIPMENTS = 2;
    private static final Pageable DESC_SECOND_PAGE = PageRequest.of(1, 10, Sort.by(Sort.Direction.DESC, "createdAt", "id"));

    @Autowired
    private ShipmentRepository shipmentRepository;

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
        for (int i = 0; i < SELLER_SHIPMENTS; i++) {
            persistShipment(buyer, address, SELLER_ID, 100L + i);
        }
        for (int i = 0; i < OTHER_SHIPMENTS; i++) {
            persistShipment(other, address, OTHER_SELLER_ID, 200L + i);
        }

        em.flush();
        em.clear();
        buyerId = buyer.getId();
    }

    private void persistShipment(MarketMember buyer, ShippingAddress address, long sellerId, long productId) {
        Order order = new Order(buyer, address);
        OrderItem item = order.addItem(sellerId, productId, "상품" + productId, null, 1000L, 900L, 1);
        em.persist(order); // items 는 cascade PERSIST
        em.persist(new Shipment(item, "CJ대한통운", "T" + productId));
    }

    @Test
    void 판매자_배송은_페이지_크기만큼만_한_쿼리로_읽는다() {
        Page<ShipmentResponse> page = countQueries(() ->
                shipmentRepository.findBySellerId(SELLER_ID, DESC_SECOND_PAGE).map(ShipmentResponse::from), 2);

        assertThat(page.getContent()).hasSize(10);
        assertThat(page.getTotalElements()).isEqualTo(SELLER_SHIPMENTS);
        assertThat(page.getTotalPages()).isEqualTo(3);
        assertThat(page.getContent()).allSatisfy(s -> assertThat(s.sellerId()).isEqualTo(SELLER_ID));
    }

    @Test
    void 관리자는_전체_배송을_최신순_페이지로_읽는다() {
        Page<ShipmentResponse> page = countQueries(() ->
                shipmentRepository.findAllWithOrder(PageRequest.of(0, 10, Sort.by(Sort.Direction.DESC, "createdAt", "id")))
                        .map(ShipmentResponse::from), 2);

        assertThat(page.getContent()).hasSize(10);
        assertThat(page.getTotalElements()).isEqualTo(SELLER_SHIPMENTS + OTHER_SHIPMENTS);
        assertThat(page.getContent())
                .extracting(ShipmentResponse::shipmentId)
                .isSortedAccordingTo((a, b) -> Long.compare(b, a));
    }

    @Test
    void 구매자_주문상세용_배송정보는_주문상품_id로_한_쿼리에_읽는다() {
        List<Long> itemIds = em.createQuery(
                        "select oi.id from OrderItem oi where oi.order.buyer.id = :buyerId order by oi.id", Long.class)
                .setParameter("buyerId", buyerId)
                .setMaxResults(3)
                .getResultList();

        List<ShipmentTracking> trackings = countQueries(() -> shipmentRepository.findTrackingByOrderItemIds(itemIds), 1);

        assertThat(trackings).extracting(ShipmentTracking::orderItemId).containsExactlyInAnyOrderElementsOf(itemIds);
        assertThat(trackings).allSatisfy(t -> {
            assertThat(t.carrier()).isEqualTo("CJ대한통운");
            assertThat(t.trackingNumber()).startsWith("T");
        });
    }

    @Test
    void 배송_등록_전_주문상품은_배송정보가_없다() {
        assertThat(shipmentRepository.findTrackingByOrderItemIds(List.of(-1L))).isEmpty();
    }

    @Test
    void 오래된순_정렬도_적용된다() {
        Page<Shipment> page = shipmentRepository.findBySellerId(SELLER_ID,
                PageRequest.of(0, 50, Sort.by(Sort.Direction.ASC, "createdAt", "id")));

        assertThat(page.getContent())
                .extracting(Shipment::getId)
                .isSortedAccordingTo(Long::compare);
    }

    /** 목록 + count 외에 쿼리가 더 나가지 않는지(응답 변환 중 지연 로딩 포함) 확인한다. */
    private <T> T countQueries(Supplier<T> action, int expected) {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        T result = action.get();
        assertThat(stats.getPrepareStatementCount()).isEqualTo(expected);
        return result;
    }
}

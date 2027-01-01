package com.thock.back.market.shipping.out;

import com.thock.back.market.domain.MarketMember;
import com.thock.back.market.domain.MarketPolicy;
import com.thock.back.market.domain.Order;
import com.thock.back.market.domain.OrderItem;
import com.thock.back.market.domain.ShippingAddress;
import com.thock.back.market.shipping.in.dto.PendingShipmentResponse;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** 발송할 주문상품: 결제가 끝났고 아직 송장을 등록하지 않은 상품만, 먼저 주문한 순서로 나온다. */
@DataJpaTest
@ActiveProfiles("test")
class ShippingOrderItemRepositoryPendingTest {

    private static final long SELLER_ID = 10L;
    private static final long OTHER_SELLER_ID = 20L;

    @Autowired
    private ShippingOrderItemRepository repository;

    @Autowired
    private EntityManager em;

    private MarketMember buyer;
    private OrderItem first;
    private OrderItem second;
    private OrderItem otherSellers;

    @BeforeEach
    void setUp() {
        MarketPolicy.PRODUCT_PAYOUT_RATE = 80.0;
        LocalDateTime now = LocalDateTime.now();
        buyer = new MarketMember("buyer@test.com", "구매자", MemberRole.USER, MemberState.ACTIVE, 1L, now, now);
        em.persist(buyer);

        // 한 주문에 두 판매자의 상품이 섞여 있다
        Order mixed = order();
        first = item(mixed, SELLER_ID, 1L);
        otherSellers = item(mixed, OTHER_SELLER_ID, 2L);
        pay(mixed);

        Order next = order();
        second = item(next, SELLER_ID, 3L);
        pay(next);

        Order unpaid = order();
        item(unpaid, SELLER_ID, 4L);
        em.persist(unpaid);

        Order registered = order();
        OrderItem preparing = item(registered, SELLER_ID, 5L);
        pay(registered);
        preparing.startPreparing();

        Order cancelled = order();
        OrderItem cancelledItem = item(cancelled, SELLER_ID, 6L);
        pay(cancelled);
        cancelledItem.cancel(CancelReasonType.CHANGE_OF_MIND, null);

        em.flush();
        em.clear();
    }

    @Test
    void 판매자는_본인_상품_중_결제가_끝나고_송장이_없는_것만_먼저_주문한_순서로_본다() {
        Page<PendingShipmentResponse> page = repository.findPendingBySellerId(SELLER_ID, PageRequest.of(0, 10));

        assertThat(page.getContent()).extracting(PendingShipmentResponse::orderItemId)
                .containsExactly(first.getId(), second.getId());
        PendingShipmentResponse item = page.getContent().get(0);
        assertThat(item.productName()).isEqualTo("상품1");
        assertThat(item.quantity()).isEqualTo(2);
        assertThat(item.buyerName()).isEqualTo("구매자");
        assertThat(item.zipCode()).isEqualTo("06234");
        assertThat(item.detailAddress()).isEqualTo("101호");
        assertThat(item.paymentDate()).isNotNull();
    }

    @Test
    void 관리자는_모든_판매자의_상품을_본다() {
        assertThat(repository.findAllPending(PageRequest.of(0, 10)).getContent())
                .extracting(PendingShipmentResponse::orderItemId)
                .containsExactly(first.getId(), otherSellers.getId(), second.getId());
    }

    @Test
    void 페이지_크기만큼_끊어_읽는다() {
        Page<PendingShipmentResponse> page = repository.findPendingBySellerId(SELLER_ID, PageRequest.of(1, 1));

        assertThat(page.getContent()).extracting(PendingShipmentResponse::orderItemId).containsExactly(second.getId());
        assertThat(page.getTotalElements()).isEqualTo(2);
    }

    private Order order() {
        return new Order(buyer, new ShippingAddress("06234", "서울시 강남구", "101호"));
    }

    private OrderItem item(Order order, long sellerId, long productId) {
        return order.addItem(sellerId, productId, "상품" + productId, null, 1000L, 900L, 2);
    }

    private void pay(Order order) {
        em.persist(order);
        order.requestPayment(0L);
        order.completePayment();
    }
}

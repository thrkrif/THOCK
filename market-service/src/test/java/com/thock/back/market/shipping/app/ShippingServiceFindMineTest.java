package com.thock.back.market.shipping.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.shipping.out.ShipmentRepository;
import com.thock.back.market.shipping.out.ShippingOrderItemRepository;
import com.thock.back.shared.member.domain.MemberRole;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 배송 목록은 판매자·관리자 전용이다. 구매자는 주문 상세에서 배송 정보를 본다. */
class ShippingServiceFindMineTest {

    private final ShipmentRepository shipmentRepository = mock(ShipmentRepository.class);
    private final ShippingOrderItemRepository orderItemRepository = mock(ShippingOrderItemRepository.class);
    private final ShippingService shippingService = new ShippingService(shipmentRepository, orderItemRepository);
    private final Pageable pageable = PageRequest.of(0, 10);

    @Test
    void 구매자는_배송_목록을_조회할_수_없다() {
        assertThatThrownBy(() -> shippingService.findMine(1L, MemberRole.USER, pageable))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.SHIPPING_SELLER_FORBIDDEN);
        verifyNoInteractions(shipmentRepository);
    }

    @Test
    void 판매자는_본인_판매분을_조회한다() {
        when(shipmentRepository.findBySellerId(anyLong(), any())).thenReturn(Page.empty());

        assertThat(shippingService.findMine(10L, MemberRole.SELLER, pageable)).isEmpty();
    }

    @Test
    void 관리자는_전체를_조회한다() {
        when(shipmentRepository.findAllWithOrder(any())).thenReturn(Page.empty());

        assertThat(shippingService.findMine(1L, MemberRole.ADMIN, pageable)).isEmpty();
    }

    @Test
    void 구매자는_발송할_주문상품을_조회할_수_없다() {
        assertThatThrownBy(() -> shippingService.findPending(1L, MemberRole.USER, pageable))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.SHIPPING_SELLER_FORBIDDEN);
        verifyNoInteractions(orderItemRepository);
    }
}

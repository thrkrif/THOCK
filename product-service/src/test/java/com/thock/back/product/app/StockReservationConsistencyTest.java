package com.thock.back.product.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.product.domain.Category;
import com.thock.back.product.domain.entity.Product;
import com.thock.back.product.out.ProductRepository;
import com.thock.back.shared.market.domain.StockEventType;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import com.thock.back.shared.market.event.MarketOrderStockChangedEvent;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 재고 예약 문제를 재현한다. 고친 뒤의 기대 동작으로 작성했고, 고치면서 하나씩 켠다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@SpringBootTest
@ActiveProfiles("test")
class StockReservationConsistencyTest {

    private static final String STAGE = "주문 Saga 3단계(주문별 재고 예약)에서 고치면서 켠다";

    @Autowired
    private ProductStockService productStockService;
    @Autowired
    private ProductQueryService productQueryService;
    @Autowired
    private ProductRepository productRepository;

    @Test
    @Disabled(STAGE)
    @DisplayName("[1] 재고 1개를 10명이 차례로 주문하면, 재고 검증을 통과한 주문은 모두 예약에 성공한다")
    void ordersThatPassStockCheck_canAlwaysReserve() {
        Long productId = givenProduct(1);
        int passed = 0;
        int reserveFailed = 0;

        for (int i = 1; i <= 10; i++) {
            // market은 주문할 때 이 값과 주문 수량을 비교한다
            int visibleStock = productQueryService.getProductsByIds(List.of(productId)).get(0).stock();
            if (visibleStock < 1) {
                continue;
            }
            passed++;
            try {
                productStockService.handle(event("ORDER-" + i, StockEventType.RESERVE, productId));
            } catch (CustomException e) {
                reserveFailed++;
            }
        }

        assertThat(passed).as("재고 검증을 통과한 주문").isPositive();
        assertThat(reserveFailed).as("검증을 통과했지만 예약에 실패한 주문").isZero();
    }

    @Test
    @Disabled(STAGE)
    @DisplayName("[2] 예약한 적 없는 주문의 해제는 다른 주문의 예약을 풀지 않는다")
    void releaseOfOrderWithoutReservation_keepsOthersReservation() {
        Long productId = givenProduct(1);
        productStockService.handle(event("ORDER-A", StockEventType.RESERVE, productId));

        productStockService.handle(event("ORDER-B", StockEventType.RELEASE, productId));

        assertThat(productRepository.findById(productId).orElseThrow().getReservedStock()).isEqualTo(1);
    }

    private Long givenProduct(int stock) {
        return productRepository.save(Product.builder()
                .sellerId(1L)
                .category(Category.KEYBOARD)
                .name("키보드")
                .price(10_000L)
                .stock(stock)
                .build()).getId();
    }

    private MarketOrderStockChangedEvent event(String orderNumber, StockEventType type, Long productId) {
        return new MarketOrderStockChangedEvent(orderNumber, type, List.of(new StockOrderItemDto(productId, 1)));
    }
}

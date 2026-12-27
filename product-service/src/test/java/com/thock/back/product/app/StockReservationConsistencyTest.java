package com.thock.back.product.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.product.domain.Category;
import com.thock.back.product.domain.entity.Product;
import com.thock.back.product.in.dto.internal.StockReservationResponse;
import com.thock.back.product.out.ProductRepository;
import com.thock.back.product.out.StockReservationRepository;
import com.thock.back.shared.market.domain.StockEventType;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import com.thock.back.shared.market.event.MarketOrderStockChangedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 주문별 재고 예약을 확인한다. 요청과 이벤트가 겹치거나 순서가 바뀌어도 다른 주문의 재고를 건드리지 않아야 한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@SpringBootTest
@ActiveProfiles("test")
class StockReservationConsistencyTest {

    @Autowired
    private ProductStockService productStockService;
    @Autowired
    private ProductQueryService productQueryService;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private StockReservationRepository stockReservationRepository;

    @BeforeEach
    void setUp() {
        stockReservationRepository.deleteAll();
    }

    @Test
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
            if (!reserve("ORDER-" + i, productId).reserved()) {
                reserveFailed++;
            }
        }

        assertThat(passed).as("재고 검증을 통과한 주문").isPositive();
        assertThat(reserveFailed).as("검증을 통과했지만 예약에 실패한 주문").isZero();
    }

    @Test
    @DisplayName("[2] 예약한 적 없는 주문의 해제는 다른 주문의 예약을 풀지 않는다")
    void releaseOfOrderWithoutReservation_keepsOthersReservation() {
        Long productId = givenProduct(1);
        reserve("ORDER-A", productId);

        handle("ORDER-B", StockEventType.RELEASE, productId);

        assertThat(reservedStock(productId)).isEqualTo(1);
    }

    @Test
    @DisplayName("재고 5개를 20명이 동시에 주문하면 5명만 예약에 성공한다")
    void concurrentOrders_neverReserveMoreThanStock() throws Exception {
        Long productId = givenProduct(5);

        List<Boolean> results = runConcurrently(20, i -> reserve("ORDER-" + i, productId).reserved());

        assertThat(results).filteredOn(reserved -> reserved).hasSize(5);
        assertThat(reservedStock(productId)).isEqualTo(5);
    }

    @Test
    @DisplayName("같은 주문의 예약 요청이 동시에 여러 번 와도 한 번만 예약하고 모두 성공으로 답한다")
    void sameOrderRequestedAgain_isReservedOnce() throws Exception {
        Long productId = givenProduct(10);

        List<Boolean> results = runConcurrently(3, i -> reserve("ORDER-1", productId).reserved());

        assertThat(results).containsOnly(true);
        assertThat(reservedStock(productId)).isEqualTo(1);
    }

    @Test
    @DisplayName("상품을 담은 순서가 서로 다른 주문이 겹쳐도 교착 상태 없이 모두 예약된다")
    void ordersWithDifferentItemOrder_doNotDeadlock() throws Exception {
        Long first = givenProduct(20);
        Long second = givenProduct(20);

        List<Boolean> results = runConcurrently(20, i -> (i % 2 == 0
                ? reserve("ORDER-" + i, first, second)
                : reserve("ORDER-" + i, second, first)).reserved());

        assertThat(results).containsOnly(true);
        assertThat(reservedStock(first)).isEqualTo(20);
        assertThat(reservedStock(second)).isEqualTo(20);
    }

    @Test
    @DisplayName("하나라도 재고가 부족하면 아무 상품도 예약하지 않고, 부족한 상품을 알려 준다")
    void oneProductOutOfStock_reservesNothing() {
        Long enough = givenProduct(10);
        Long soldOut = givenProduct(0);

        StockReservationResponse response = reserve("ORDER-1", enough, soldOut);

        assertThat(response).isEqualTo(new StockReservationResponse(false, List.of(soldOut)));
        assertThat(reservedStock(enough)).isZero();
        assertThat(stockReservationRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("해제가 먼저 처리된 주문은 늦게 도착한 예약 요청이 재고를 잡지 못한다")
    void reserveArrivingAfterRelease_takesNoStock() {
        Long productId = givenProduct(1);
        handle("ORDER-1", StockEventType.RELEASE, productId);

        assertThat(reserve("ORDER-1", productId).reserved()).isFalse();

        assertThat(reservedStock(productId)).isZero();
        assertThat(reserve("ORDER-2", productId).reserved()).as("다른 주문은 예약할 수 있다").isTrue();
    }

    @Test
    @DisplayName("해제와 구매 확정은 이벤트가 다시 와도 한 번만 반영된다")
    void repeatedEvents_changeStockOnce() {
        Long productId = givenProduct(10);
        List.of("ORDER-1", "ORDER-2", "ORDER-3").forEach(order -> reserve(order, productId));

        for (int i = 0; i < 2; i++) {
            handle("ORDER-1", StockEventType.RELEASE, productId);
            handle("ORDER-2", StockEventType.COMMIT, productId);
        }

        assertThat(reservedStock(productId)).as("ORDER-3만 남는다").isEqualTo(1);
        assertThat(productRepository.findById(productId).orElseThrow().getStock()).isEqualTo(9);
    }

    @Test
    @DisplayName("재고를 잡지 않은 주문의 구매 확정은 다른 주문의 예약을 쓰지 않고 실패한다")
    void commitWithoutReservation_fails() {
        Long productId = givenProduct(1);
        reserve("ORDER-A", productId);

        assertThatThrownBy(() -> handle("ORDER-B", StockEventType.COMMIT, productId))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PRODUCT_RESERVED_STOCK_NOT_ENOUGH));

        assertThat(reservedStock(productId)).isEqualTo(1);
    }

    @Test
    @DisplayName("판매자가 상품 하나를 지웠어도 같은 주문의 나머지 재고는 풀린다")
    void releaseWithDeletedProduct_releasesTheRest() {
        Long remaining = givenProduct(1);
        Long deleted = givenProduct(1);
        reserve("ORDER-1", remaining, deleted);
        productRepository.deleteById(deleted);

        handle("ORDER-1", StockEventType.RELEASE, remaining, deleted);

        assertThat(reservedStock(remaining)).isZero();
    }

    @Test
    @DisplayName("재고가 부족한 예약 이벤트는 실패로 남긴다")
    void reserveEventOutOfStock_fails() {
        Long productId = givenProduct(0);

        assertThatThrownBy(() -> handle("ORDER-1", StockEventType.RESERVE, productId))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PRODUCT_STOCK_NOT_ENOUGH));
    }

    private <T> List<T> runConcurrently(int count, IntFunction<T> task) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = IntStream.rangeClosed(1, count)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return task.apply(i);
                    }))
                    .toList();
            start.countDown();

            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private StockReservationResponse reserve(String orderNumber, Long... productIds) {
        return productStockService.reserve(orderNumber, itemsOf(productIds));
    }

    private void handle(String orderNumber, StockEventType type, Long... productIds) {
        productStockService.handle(new MarketOrderStockChangedEvent(orderNumber, type, itemsOf(productIds)));
    }

    private List<StockOrderItemDto> itemsOf(Long... productIds) {
        return Arrays.stream(productIds).map(id -> new StockOrderItemDto(id, 1)).toList();
    }

    private int reservedStock(Long productId) {
        return productRepository.findById(productId).orElseThrow().getReservedStock();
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
}

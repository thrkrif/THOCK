package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.in.dto.req.OrderCreateRequest;
import com.thock.back.market.in.dto.res.OrderCreateResponse;
import com.thock.back.market.out.api.dto.ProductInfo;
import com.thock.back.market.out.api.dto.StockReservationRequest;
import com.thock.back.market.out.api.dto.StockReservationResult;
import com.thock.back.shared.market.domain.CancelReasonType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 주문 생성 흐름을 조율한다. 재고를 예약한 뒤 결제를 요청하고, 예약하지 못하면 주문을 취소한다.
 *
 * <pre>
 * [트랜잭션: 주문 저장, 쿠폰 사용] → 재고 예약 → [트랜잭션: 결제 요청]
 *                                      └ 실패 → [트랜잭션: 취소, 쿠폰 복원, 재고 해제 이벤트]
 * </pre>
 *
 * 외부 API(상품, 지갑, 재고)는 트랜잭션 밖에서 호출하고, DB 작업은 OrderCreationTransaction에 맡긴다.
 * 여기에 @Transactional을 붙이면 API 응답을 기다리는 동안 커넥션을 점유하고, 중간에 실패하면 취소할 주문까지 롤백된다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MarketCreateOrderUseCase {
    private final OrderCreationTransaction orderCreationTransaction;
    private final MarketCancelOrderPaymentUseCase marketCancelOrderPaymentUseCase;
    private final MarketSupport marketSupport; // 외부 API 호출

    // Facade에서 접근해야 하므로 public으로 연다
    public OrderCreateResponse findExistingOrderByIdempotencyKey(Long memberId, String idempotencyKey) {
        // 조회 시에는 키가 없으면 그냥 null 반환 (예외 X)
        String normalizedIdempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        if (normalizedIdempotencyKey == null) {
            return null;
        }

        return orderCreationTransaction.findExistingOrder(memberId, normalizedIdempotencyKey)
                .map(order -> {
                    log.info("멱등 키 재요청 감지: memberId={}, orderId={}, orderNumber={}",
                            memberId, order.orderId(), order.orderNumber());

                    // TODO: 향후 Order 엔티티에 결제 금액을 캐싱하여 지갑(Wallet) 외부 API 호출 의존성 제거 고려
                    Long balance = marketSupport.getWallet(memberId).getBalance();
                    return order.withPgAmount(Math.max(0L, order.totalSalePrice() - balance));
                })
                .orElse(null);
    }

    // Facade에서 호출하는 실제 생성 로직
    public OrderCreateResponse createOrder(Long memberId, OrderCreateRequest request, String idempotencyKey) {
        // 생성 진입점에서는 멱등성 키 필수 검증 (없으면 예외)
        String normalizedIdempotencyKey = validateAndNormalizeIdempotencyKey(idempotencyKey);

        List<Long> productIds = orderCreationTransaction.validateAndGetProductIds(memberId, request);

        Map<Long, ProductInfo> productMap = marketSupport.getProducts(productIds).stream()
                .collect(Collectors.toMap(ProductInfo::getId, Function.identity()));
        Long balance = marketSupport.getWallet(memberId).getBalance();

        StockReservationRequest reservation =
                orderCreationTransaction.saveOrder(memberId, request, normalizedIdempotencyKey, productMap);
        // 여기부터 서버가 멈추면 주문이 PENDING_STOCK으로 남고, OrderTimeoutScheduler가 취소한다
        reserveStock(reservation, productMap);
        return orderCreationTransaction.requestPayment(reservation.orderNumber(), balance);
    }

    private void reserveStock(StockReservationRequest reservation, Map<Long, ProductInfo> productMap) {
        StockReservationResult result;
        try {
            result = marketSupport.reserveStock(reservation);
        } catch (RuntimeException e) {
            // 예약됐는지 알 수 없다. 예약됐더라도 취소할 때 보내는 해제 이벤트가 풀어 준다
            log.warn("재고 예약 결과를 알 수 없어 주문을 취소합니다: orderNumber={}", reservation.orderNumber(), e);
            marketCancelOrderPaymentUseCase.cancelBySystem(reservation.orderNumber(), CancelReasonType.STOCK_CHECK_FAILED);
            throw new CustomException(ErrorCode.SERVICE_UNAVAILABLE, e);
        }

        if (result.reserved()) {
            return;
        }

        marketCancelOrderPaymentUseCase.cancelBySystem(reservation.orderNumber(), CancelReasonType.OUT_OF_STOCK);
        String names = result.outOfStockProductIds().stream()
                .map(id -> productMap.get(id).getName())
                .collect(Collectors.joining(", "));
        // 부족한 상품이 없으면, 예약하는 사이에 사용자가 취소해서 해제가 먼저 처리된 주문이다
        throw names.isEmpty()
                ? new CustomException(ErrorCode.ORDER_ALREADY_CANCELLED)
                : new CustomException(ErrorCode.CART_PRODUCT_OUT_OF_STOCK, names + " 상품의 재고가 부족합니다.");
    }

    // 단순 정규화 (null 반환 허용 - 조회용)
    private String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            return null;
        }
        return idempotencyKey.trim();
    }

    // 정규화 + 필수값 검증 (예외 발생 - 생성용)
    private String validateAndNormalizeIdempotencyKey(String idempotencyKey) {
        String normalized = normalizeIdempotencyKey(idempotencyKey);
        if (normalized == null) {
            throw new CustomException(ErrorCode.ORDER_IDEMPOTENCY_KEY_REQUIRED);
        }
        return normalized;
    }
}

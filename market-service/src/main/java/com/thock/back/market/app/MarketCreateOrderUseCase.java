package com.thock.back.market.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.market.in.dto.req.OrderCreateRequest;
import com.thock.back.market.in.dto.res.OrderCreateResponse;
import com.thock.back.market.out.api.dto.ProductInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 주문 생성 흐름을 조율한다.
 * 외부 API(상품, 지갑)는 트랜잭션 밖에서 호출하고, DB 작업은 OrderCreationTransaction에 맡긴다.
 * 여기에 @Transactional을 붙이면 API 응답을 기다리는 동안 커넥션을 점유하게 되므로 붙이지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MarketCreateOrderUseCase {
    private final OrderCreationTransaction orderCreationTransaction;
    private final MarketSupport marketSupport; // 조회 전용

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

        return orderCreationTransaction.saveOrder(memberId, request, normalizedIdempotencyKey, productMap, balance);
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

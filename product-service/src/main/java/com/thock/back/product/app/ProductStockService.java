package com.thock.back.product.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.product.domain.StockReservationStatus;
import com.thock.back.product.domain.entity.Product;
import com.thock.back.product.domain.entity.StockReservation;
import com.thock.back.product.in.dto.internal.StockReservationResponse;
import com.thock.back.product.out.ProductRepository;
import com.thock.back.product.out.StockReservationRepository;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import com.thock.back.shared.market.event.MarketOrderStockChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 주문의 재고를 예약하고, 취소되면 풀고, 구매가 확정되면 뺀다.
 * 모든 작업은 상품을 먼저 잠근 뒤 예약 기록을 읽는다. 같은 주문의 예약과 해제가 겹쳐도 하나씩 처리된다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProductStockService {

    private final ProductRepository productRepository;
    private final StockReservationRepository stockReservationRepository;

    /**
     * 주문에 담긴 상품을 모두 예약한다. 하나라도 부족하면 아무것도 예약하지 않는다.
     * 응답이 늦으면 같은 요청이 다시 올 수 있으므로, 이미 예약한 주문은 다시 예약하지 않고 같은 결과를 돌려준다.
     */
    @Transactional
    public StockReservationResponse reserve(String orderNumber, List<StockOrderItemDto> items) {
        Map<Long, Integer> quantities = quantityByProductId(items);
        Map<Long, Product> products = lockProducts(quantities);

        List<StockReservation> existing = stockReservationRepository.findByOrderNumber(orderNumber);
        if (!existing.isEmpty()) {
            // 해제가 먼저 처리된 주문은 이미 취소됐으므로 예약하지 않는다
            boolean reserved = existing.stream().noneMatch(reservation -> reservation.is(StockReservationStatus.RELEASED));
            return new StockReservationResponse(reserved, List.of());
        }

        List<Long> outOfStock = quantities.entrySet().stream()
                .filter(item -> !products.containsKey(item.getKey())
                        || products.get(item.getKey()).getAvailableStock() < item.getValue())
                .map(Map.Entry::getKey)
                .toList();
        if (!outOfStock.isEmpty()) {
            return new StockReservationResponse(false, outOfStock);
        }

        quantities.forEach((productId, quantity) -> {
            products.get(productId).reserve(quantity);
            stockReservationRepository.save(
                    new StockReservation(orderNumber, productId, quantity, StockReservationStatus.RESERVED));
        });
        return new StockReservationResponse(true, List.of());
    }

    // 주문의 재고 변경 이벤트 처리 (예약, 해제, 커밋)
    @Transactional
    public void handle(MarketOrderStockChangedEvent event) {

        // 이벤트 유효성 검사
        if (event == null || event.items() == null || event.items().isEmpty()) {
            return;
        }

        switch (event.eventType()) {
            // 결제가 끝난 뒤에 예약하던 때의 이벤트. market이 예약 API를 쓰게 되면 더는 오지 않는다
            case RESERVE -> {
                if (!reserve(event.orderNumber(), event.items()).reserved()) {
                    throw new CustomException(ErrorCode.PRODUCT_STOCK_NOT_ENOUGH);
                }
            }
            case RELEASE -> release(event.orderNumber(), quantityByProductId(event.items()));
            case COMMIT -> commit(event.orderNumber(), quantityByProductId(event.items()));
        }
    }

    private void release(String orderNumber, Map<Long, Integer> quantities) {
        Map<Long, Product> products = lockProducts(quantities);
        Map<Long, StockReservation> reservations = reservationByProductId(orderNumber);

        quantities.forEach((productId, quantity) -> {
            StockReservation reservation = reservations.get(productId);
            if (reservation == null) {
                // 예약에 실패했거나 예약 요청이 아직 오는 중인 주문이다. 늦게 도착한 요청이 재고를 잡지 못하게 기록해 둔다
                stockReservationRepository.save(
                        new StockReservation(orderNumber, productId, quantity, StockReservationStatus.RELEASED));
            } else if (reservation.is(StockReservationStatus.RESERVED)) {
                // 그 사이 판매자가 지운 상품은 되돌릴 재고가 없다. 같은 주문의 다른 상품은 풀어야 하므로 넘어간다
                Optional.ofNullable(products.get(productId))
                        .ifPresent(product -> product.release(reservation.getQuantity()));
                reservation.changeStatus(StockReservationStatus.RELEASED);
            }
        });
    }

    private void commit(String orderNumber, Map<Long, Integer> quantities) {
        Map<Long, Product> products = lockProducts(quantities);
        Map<Long, StockReservation> reservations = reservationByProductId(orderNumber);

        quantities.keySet().forEach(productId -> {
            StockReservation reservation = reservations.get(productId);
            if (reservation != null && reservation.is(StockReservationStatus.COMMITTED)) {
                return;
            }
            if (reservation == null || !reservation.is(StockReservationStatus.RESERVED)) {
                // 재고를 잡지 않은 상품이 팔렸다. 넘어가면 재고가 틀린 채로 남으므로 DLQ로 보내 확인한다
                log.error("예약 기록이 없는 상품의 구매가 확정됐습니다 - orderNumber={}, productId={}", orderNumber, productId);
                throw new CustomException(ErrorCode.PRODUCT_RESERVED_STOCK_NOT_ENOUGH);
            }
            Optional.ofNullable(products.get(productId))
                    .ifPresent(product -> product.commit(reservation.getQuantity()));
            reservation.changeStatus(StockReservationStatus.COMMITTED);
        });
    }

    // 상품 ID 순서로 모은다. 저장 순서가 같아야 서로 다른 주문이 교착 상태에 빠지지 않는다
    private Map<Long, Integer> quantityByProductId(List<StockOrderItemDto> items) {
        return items.stream().collect(Collectors.toMap(
                StockOrderItemDto::productId, StockOrderItemDto::quantity, Integer::sum, TreeMap::new));
    }

    private Map<Long, Product> lockProducts(Map<Long, Integer> quantities) {
        return productRepository.findAllByIdInForUpdate(List.copyOf(quantities.keySet())).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
    }

    private Map<Long, StockReservation> reservationByProductId(String orderNumber) {
        return stockReservationRepository.findByOrderNumber(orderNumber).stream()
                .collect(Collectors.toMap(StockReservation::getProductId, Function.identity()));
    }
}

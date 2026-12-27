package com.thock.back.market.domain;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.global.jpa.entity.BaseIdAndTime;
import com.thock.back.shared.market.domain.CancelReasonType;
import com.thock.back.shared.market.domain.StockEventType;
import com.thock.back.shared.market.dto.OrderDto;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import com.thock.back.shared.market.event.MarketOrderBeforePaymentCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentCompletedEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestedEvent;
import com.thock.back.shared.market.event.MarketOrderSettlementEvent;
import com.thock.back.shared.market.event.MarketOrderStockChangedEvent;
import com.thock.back.shared.payment.dto.BeforePaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import com.thock.back.shared.settlement.dto.SettlementOrderItemDto;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static jakarta.persistence.CascadeType.PERSIST;
import static jakarta.persistence.CascadeType.REMOVE;
import static jakarta.persistence.FetchType.LAZY;


@Entity
@Table(name = "market_orders",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_orders_buyer_id_idempotency_key",
                        columnNames = {"buyer_id", "idempotency_key"}
                )
        },
        indexes = {
                // 상태별 집계(메트릭), 결제 타임아웃 스케줄러 (V4)
                @Index(name = "idx_orders_state_request_payment", columnList = "state, request_payment_date"),
                // 내 주문 목록 페이징: buyer_id 조건 + created_at 정렬 (V7)
                @Index(name = "idx_orders_buyer_created", columnList = "buyer_id, created_at")
        })
@Getter
@NoArgsConstructor
@Slf4j
public class Order extends BaseIdAndTime {
    @ManyToOne(fetch = LAZY)
    @JoinColumn(name = "buyer_id", nullable = false)
    private MarketMember buyer;

    @Column(unique = true, nullable = false, length = 50)
    private String orderNumber;

    @Column(name = "idempotency_key", length = 100)
    private String idempotencyKey;

    @OneToMany(mappedBy = "order", cascade = {PERSIST, REMOVE}, orphanRemoval = true)
    private List<OrderItem> items = new ArrayList<>();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderState state;

    @Version
    private Long version;

    // 구매자 관점의 금액만
    private Long totalPrice;
    private Long totalSalePrice;
    private Long totalDiscountAmount;

    @Column(name = "coupon_id")
    private Long couponId;

    @Column(nullable = false)
    private Long couponDiscountAmount;

    // 배송지 정보
    @Embedded
    private ShippingAddress shippingAddress;

    // 결제 관련 시간
    private LocalDateTime requestPaymentDate;  // 결제 요청 시간
    private LocalDateTime paymentDate;         // 결제 완료 시간
    private LocalDateTime cancelDate;          // 취소 시간

    public Order(MarketMember buyer, ShippingAddress shippingAddress) {
        if (buyer == null) {
            throw new CustomException(ErrorCode.CART_USER_NOT_FOUND);
        }

        if (shippingAddress == null) {
            throw new IllegalArgumentException("shippingAddress is required");
        }

        this.buyer = buyer;
        this.orderNumber = generateOrderNumber();
        this.state = OrderState.PENDING_STOCK;
        this.shippingAddress = new ShippingAddress(
                shippingAddress.getZipCode(),
                shippingAddress.getBaseAddress(),
                shippingAddress.getDetailAddress()
        );
        this.totalPrice = 0L;
        this.totalSalePrice = 0L;
        this.totalDiscountAmount = 0L;
        this.couponDiscountAmount = 0L;
    }

    /**
     * 주문번호 생성: ORDER-20250119-{UUID 12자리}
     */
    private String generateOrderNumber() {
        String date = LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String uuid = UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return "ORDER-" + date + "-" + uuid;
    }

    // ProductInfo를 받아서 스냅샷 저장
    public OrderItem addItem(Long sellerId, Long productId, String productName, String productImageUrl,
                             Long price, Long salePrice, Integer quantity) {
        OrderItem orderItem = new OrderItem(this, sellerId, productId, productName, productImageUrl,
                price, salePrice, quantity);

        this.items.add(orderItem);

        this.totalPrice += orderItem.getTotalPrice();
        this.totalSalePrice += orderItem.getTotalSalePrice();
        this.totalDiscountAmount += orderItem.getDiscountAmount();

        return orderItem;
    }

    public boolean hasItems() {
        return !items.isEmpty();
    }

    /**
     * 결제 요청. 재고를 예약한 뒤에만 부를 수 있다
     * @param balance 사용자 예치금
     * pgAmount : PG로 결제할 금액 (totalSalePrice - balance)
     * pgAmount <= 0: 예치금으로 충분 → MarketOrderPaymentCompletedEvent (pgAmount 없이)
     * pgAmount > 0: PG 결제 필요 → MarketOrderPaymentRequestedEvent (pgAmount 포함)
     */
    public void requestPayment(Long balance) {
        if (this.state != OrderState.PENDING_STOCK) {
            throw new CustomException(ErrorCode.ORDER_INVALID_STATE);
        }

        this.state = OrderState.PENDING_PAYMENT;
        this.requestPaymentDate = LocalDateTime.now();

        Long pgAmount = Math.max(0L, this.totalSalePrice - balance);

        if (pgAmount <= 0) {
            // 예치금으로 충분 - pgAmount 없이 이벤트 발행
            log.info("💰 예치금 결제: orderId={}, orderNumber={}, totalAmount={}, balance={}",
                    getId(), orderNumber, totalSalePrice, balance);

            publishEvent(new MarketOrderPaymentCompletedEvent(this.toDto()));
        } else {
            // PG 결제 필요 - pgAmount 포함하여 이벤트 발행
            log.info("💳 PG 결제 요청: orderId={}, orderNumber={}, totalAmount={}, pgAmount={}",
                    getId(), orderNumber, totalSalePrice, pgAmount);

            publishEvent(new MarketOrderPaymentRequestedEvent(this.toDto(), pgAmount));
        }
    }

    /**
     * 결제 완료 처리 (Payment 모듈이 호출)
     * @return 결제 완료로 바뀌었으면 true. 이미 처리했거나 취소된 주문이면 false
     */
    public boolean completePayment() {
        // 이미 결제된 주문이면 조용히 무시 (멱등성 보장)
        if (isPaid()) {
            log.info("이미 결제 완료된 주문 (중복 이벤트 무시): orderNumber={}", orderNumber);
            return false;
        }

        if (this.state == OrderState.CANCELLED) {
            refundLatePayment();
            return false;
        }

        if (this.state != OrderState.PENDING_PAYMENT) {
            throw new CustomException(ErrorCode.ORDER_INVALID_STATE);
        }

        this.state = OrderState.PAYMENT_COMPLETED;
        this.paymentDate = LocalDateTime.now();

        // 모든 OrderItem도 결제 완료 상태로 변경
        this.items.forEach(OrderItem::completePayment);

        log.info("✅ 결제 완료: orderId={}, orderNumber={}, paymentDate={}",
                getId(), orderNumber, paymentDate);

        // Settlement 이벤트 발행 (결제 완료)
        publishSettlementEvent(SettlementEventType.PAYMENT_COMPLETED);
        return true;
    }

    /**
     * 취소와 결제가 겹쳐, 취소된 주문의 결제가 뒤늦게 완료됐다. 이유를 따지지 않고 받은 돈을 돌려준다.
     * 정산에서 결제와 환불이 짝을 이루도록 결제 이벤트도 보낸다. 환불만 보내면 팔지 않은 금액이 차감된다.
     */
    private void refundLatePayment() {
        this.paymentDate = LocalDateTime.now();
        log.warn("취소된 주문의 결제가 완료되어 환불합니다: orderNumber={}, refundAmount={}", orderNumber, totalSalePrice);

        publishSettlementEvent(SettlementEventType.PAYMENT_COMPLETED);
        publishPaymentCancelRequest("취소된 주문의 결제", this.totalSalePrice);
    }

    /**
     * 주문 전체 취소. 결제하기 전이면 잡아 둔 재고와 결제 요청을 되돌리고, 결제했으면 환불을 요청한다.
     */
    public void cancel(CancelReasonType cancelReasonType, String cancelReasonDetail) {
        if (!this.state.isCancellable()) {
            throw new CustomException(ErrorCode.ORDER_CANNOT_CANCEL);
        }

        OrderState previousState = this.state;

        // 모든 OrderItem 취소
        this.items.forEach(item -> item.cancel(cancelReasonType, cancelReasonDetail));

        this.state = OrderState.CANCELLED;
        this.cancelDate = LocalDateTime.now();

        log.info("🚫 주문 전체 취소: orderId={}, orderNumber={}, previousState={}, reason={}",
                getId(), orderNumber, previousState, cancelReasonType);

        // 결제한 주문의 재고는 환불이 끝났을 때 푼다 (completeRefund)
        if (isPaid()) {
            log.info("💸 환불 필요: orderId={}, refundAmount={}", getId(), totalSalePrice);

            publishPaymentCancelRequest(
                    String.format("주문 전체 취소 (사유: %s)", formatCancelReason(cancelReasonType, cancelReasonDetail)),
                    this.totalSalePrice
            );
            return;
        }

        // 재고가 부족하다는 답을 받았어도, 먼저 보낸 요청이 늦게 처리되어 예약될 수 있다. 예약 여부를 따지지 않고 항상 해제를 요청한다
        publishStockEvent(StockEventType.RELEASE, this.items);

        if (previousState == OrderState.PENDING_PAYMENT) {
            // Payment 모듈에 결제 전 취소 알림 (REQUESTED → CANCELED)
            publishEvent(new MarketOrderBeforePaymentCanceledEvent(new BeforePaymentCancelRequestDto(this.orderNumber)));
        }
    }

    /**
     * 부분 취소
     */
    public void cancelItems(List<Long> orderItemIds, CancelReasonType cancelReasonType, String cancelReasonDetail) {
        List<OrderItem> orderItems = findOrderItemsByIds(orderItemIds);
        validateCancellableItems(orderItems);

        if (this.state.isBeforePayment()) {
            // 결제할 금액을 이미 payment에 보냈으므로 일부만 뺄 수 없다
            if (!orderItems.containsAll(this.items)) {
                throw new CustomException(ErrorCode.ORDER_PARTIAL_CANCEL_NOT_ALLOWED);
            }
            cancel(cancelReasonType, cancelReasonDetail);
            return;
        }

        Long refundAmount = calculateRefundAmount(orderItems);

        // 4. 각 아이템 취소 처리
        orderItems.forEach(item -> item.cancel(cancelReasonType, cancelReasonDetail));
        updateStateFromItems();

        log.info("🚫 상품 부분 취소: orderId={}, count={}, reason={}",
                getId(), orderItemIds.size(), cancelReasonType);

        // 앞선 취소에서 낸 돈을 이미 모두 돌려줬다. 그 환불이 끝날 때 이 상품도 함께 환불 완료가 된다
        if (refundAmount == 0 && this.totalSalePrice > 0) {
            return;
        }

        // 5. 결제 완료 후에만 환불 이벤트 (한 번만 발행)
        if (this.isPaid()) {
            publishPaymentCancelRequest(
                    String.format(
                            "주문 상품 부분 취소 (%d개, 사유: %s)",
                            orderItems.size(),
                            formatCancelReason(cancelReasonType, cancelReasonDetail)
                    ),
                    refundAmount
            );

            log.info("💸 부분 환불 요청: orderId={}, refundAmount={}", getId(), refundAmount);
        }
    }

    /**
     * 환불 완료 처리 (Payment 모듈에서 환불 완료 이벤트 수신 시)
     * 부분 환불 시 나머지 아이템들은 강제 구매확정 처리
     * 이후 추가 취소/환불은 CS 처리로 진행
     * TODO: 환불 주문 건 정산으로 넘기기, 각 orderItem에 대해서 수량 별 취소까지 가능
     */
    public void completeRefund(){
        // 이미 부분, 전체 환불이면 무시 (멱등성)
        if (this.state == OrderState.PARTIALLY_REFUNDED || this.state == OrderState.REFUNDED) {
            log.info("이미 환불 완료된 주문 (중복 이벤트 무시): orderNumber={}", orderNumber);
            return;
        }

        // 주문 취소 이후 상태 : 환불 가능한 상태 체크
        if (!this.state.canCompleteRefund()) {
            throw new CustomException(ErrorCode.ORDER_CANNOT_REFUND);
        }

        // 1. 취소된 아이템들을 환불 완료로 변경
        this.items.stream()
                .filter(item -> item.getState().canCompleteRefund())
                .forEach(OrderItem::completeRefund);

        // 2. 활성 상태 아이템들을 강제 구매확정 처리
        List<OrderItem> forceConfirmedItems = this.items.stream()
                .filter(item -> item.getState().isActiveState())
                .toList();
        forceConfirmedItems.forEach(OrderItem::forceConfirm);

        // 3. 상태 결정: 모든 아이템이 REFUNDED인지 확인
        boolean allRefunded = this.items.stream()
                .allMatch(item -> item.getState() == OrderItemState.REFUNDED);

        // 4. Settlement 이벤트 발행: 환불 아이템 + 강제 구매확정 아이템
        List<OrderItem> refundedOrderItems = this.items.stream()
                .filter(item -> item.getState() == OrderItemState.REFUNDED)
                .toList();

        List<SettlementOrderItemDto> refundedItems = refundedOrderItems.stream()
                .map(item -> item.toSettlementDto(SettlementEventType.REFUND_COMPLETED))
                .toList();

        List<SettlementOrderItemDto> confirmedItems = forceConfirmedItems.stream()
                .map(item -> item.toSettlementDto(SettlementEventType.PURCHASE_CONFIRMED))
                .toList();

        if (!refundedItems.isEmpty()) {
            publishEvent(new MarketOrderSettlementEvent(refundedItems));
            log.info("📊 환불 Settlement 이벤트 발행: orderNumber={}, count={}", orderNumber, refundedItems.size());
            publishStockEvent(StockEventType.RELEASE, refundedOrderItems);
        }

        if (!confirmedItems.isEmpty()) {
            publishEvent(new MarketOrderSettlementEvent(confirmedItems));
            log.info("📊 환불 Settlement 이벤트 발행: orderNumber={}, count={}", orderNumber, confirmedItems.size());
            publishStockEvent(StockEventType.COMMIT, forceConfirmedItems);
        }


        if (allRefunded) {
            this.state = OrderState.REFUNDED;
            log.info("💰 전체 환불 완료: orderId={}, orderNumber={}", getId(), getOrderNumber());
        } else {
            this.state = OrderState.PARTIALLY_REFUNDED;
            log.info("💰 부분 환불 완료: orderId={}, orderNumber={}", getId(), getOrderNumber());
        }
    }

    /**
     * 주문 전체 구매 확정
     */
    public void confirm() {
        if (!this.state.isConfirmable()) {
            throw new CustomException(ErrorCode.ORDER_INVALID_STATE);
        }

        // 모든 OrderItem 구매 확정
        this.items.forEach(OrderItem::confirm);
        this.state = OrderState.CONFIRMED;

        log.info("✅ 전체 구매 확정: orderId={}, orderNumber={}", getId(), orderNumber);

        // Settlement 이벤트 발행 (구매 확정)
        publishSettlementEvent(SettlementEventType.PURCHASE_CONFIRMED);
        // Product 재고 확정(실차감) 이벤트 발행
        publishStockEvent(StockEventType.COMMIT, this.items);
    }

    /**
     * 부분 구매 확정
     */
    public void confirmItems(List<Long> orderItemIds) {
        List<OrderItem> targetItems = findOrderItemsByIds(orderItemIds);
        validateConfirmableItems(targetItems);

        targetItems.forEach(OrderItem::confirm);

        // 4. Order 상태 업데이트
        updateStateFromItems();
        log.info("✅ 부분 구매 확정: orderId={}, orderNumber={}, itemCount={}",
                getId(), getOrderNumber(), orderItemIds.size());

        // 5. Settlement 이벤트 발행 (확정된 아이템들만)
        List<SettlementOrderItemDto> confirmedItems = targetItems.stream()
                .map(item -> item.toSettlementDto(SettlementEventType.PURCHASE_CONFIRMED))
                .toList();

        if (!confirmedItems.isEmpty()) {
            publishEvent(new MarketOrderSettlementEvent(confirmedItems));
            log.info("📊 부분 구매 확정 Settlement 이벤트 발행: orderNumber={}, count={}",
                    orderNumber, confirmedItems.size());
            publishStockEvent(StockEventType.COMMIT, targetItems);
        }

    }

    /**
     * Order 전체 상태를 OrderItem 상태 기반으로 계산
     */
    public void updateStateFromItems() {
        if (items.isEmpty()) {
            return;
        }

        int totalItems = items.size();
        Map<OrderItemState, Long> stateCounts = buildStateCounts();
        long confirmedCount = getStateCount(stateCounts, OrderItemState.CONFIRMED);
        long cancelledCount = getStateCount(stateCounts, OrderItemState.CANCELLED);
        long refundedCount = getStateCount(stateCounts, OrderItemState.REFUNDED);
        long deliveredCount = getStateCount(stateCounts, OrderItemState.DELIVERED);
        long shippingCount = getStateCount(stateCounts, OrderItemState.SHIPPING);
        long preparingCount = getStateCount(stateCounts, OrderItemState.PREPARING);
        long paymentCompletedCount = getStateCount(stateCounts, OrderItemState.PAYMENT_COMPLETED);

        // 취소/환불된 아이템 수
        long cancelledOrRefundedCount = cancelledCount + refundedCount;

        // 1. 모든 아이템이 구매 확정
        if (confirmedCount == totalItems) {
            this.state = OrderState.CONFIRMED;
        }
        // 2. 모든 아이템이 환불 완료
        else if (refundedCount == totalItems) {
            this.state = OrderState.REFUNDED;
        }
        // 3. 모든 아이템이 취소됨
        else if (cancelledCount == totalItems) {
            this.state = OrderState.CANCELLED;
        }
        // 4. 일부 아이템 환불 완료 (나머지는 구매 확정)
        else if (refundedCount > 0 && (refundedCount + confirmedCount) == totalItems) {
            this.state = OrderState.PARTIALLY_REFUNDED;
        }
        // 5. 일부 아이템 취소 (환불 대기 중)
        else if (cancelledOrRefundedCount > 0) {
            this.state = OrderState.PARTIALLY_CANCELLED;
        }
        // 6. 모든 아이템 배송 완료
        else if (deliveredCount == totalItems) {
            this.state = OrderState.DELIVERED;
        }
        // 일부 상품만 배송 완료된 경우에도 배송 진행 상태로 표시
        else if (deliveredCount > 0) {
            this.state = OrderState.PARTIALLY_SHIPPED;
        }
        // 7. 배송 중
        else if (shippingCount > 0) {
            this.state = (shippingCount + deliveredCount) == totalItems ?
                    OrderState.SHIPPING : OrderState.PARTIALLY_SHIPPED;
        }
        // 8. 배송 준비 중
        else if (preparingCount > 0) {
            this.state = OrderState.PREPARING;
        }
        // 9. 결제 완료 상태 유지
        else if (paymentCompletedCount == totalItems) {
            this.state = OrderState.PAYMENT_COMPLETED;
        }
    }

    private List<OrderItem> findOrderItemsByIds(List<Long> orderItemIds) {
        Map<Long, OrderItem> itemById = this.items.stream()
                .collect(Collectors.toMap(OrderItem::getId, item -> item));

        return orderItemIds.stream()
                .map(id -> {
                    OrderItem orderItem = itemById.get(id);
                    if (orderItem == null) {
                        throw new CustomException(ErrorCode.ORDER_ITEM_NOT_FOUND);
                    }
                    return orderItem;
                })
                .toList();
    }

    private void validateCancellableItems(List<OrderItem> orderItems) {
        orderItems.forEach(item -> {
            if (!item.getState().isCancellable()) {
                throw new CustomException(ErrorCode.ORDER_CANNOT_CANCEL);
            }
        });
    }

    private void validateConfirmableItems(List<OrderItem> orderItems) {
        orderItems.forEach(item -> {
            if (!item.getState().isConfirmable()) {
                throw new CustomException(ErrorCode.ORDER_INVALID_STATE);
            }
        });
    }

    // 쿠폰을 쓴 주문은 상품 금액의 합이 낸 돈보다 크다. 나눠서 취소해도 낸 돈까지만 돌려준다
    private Long calculateRefundAmount(List<OrderItem> orderItems) {
        List<OrderItem> canceledBefore = this.items.stream()
                .filter(item -> item.getState() == OrderItemState.CANCELLED)
                .toList();
        long refundable = Math.max(this.totalSalePrice - sumSalePrice(canceledBefore), 0L);
        return Math.min(sumSalePrice(orderItems), refundable);
    }

    private long sumSalePrice(List<OrderItem> orderItems) {
        return orderItems.stream()
                .mapToLong(OrderItem::getTotalSalePrice)
                .sum();
    }

    private String formatCancelReason(CancelReasonType cancelReasonType, String cancelReasonDetail) {
        if (cancelReasonType == CancelReasonType.ETC && cancelReasonDetail != null) {
            return String.format("%s: %s", cancelReasonType.getDescription(), cancelReasonDetail);
        }
        return cancelReasonType.getDescription();
    }

    private void publishPaymentCancelRequest(String cancelReasonMessage, Long cancelAmount) {
        PaymentCancelRequestDto cancelDto = new PaymentCancelRequestDto(
                this.orderNumber,
                cancelReasonMessage,
                cancelAmount,
                UUID.randomUUID().toString()
        );
        publishEvent(new MarketOrderPaymentRequestCanceledEvent(cancelDto));
    }

    private Map<OrderItemState, Long> buildStateCounts() {
        return this.items.stream()
                .collect(Collectors.groupingBy(
                        OrderItem::getState,
                        () -> new EnumMap<>(OrderItemState.class),
                        Collectors.counting()
                ));
    }

    private long getStateCount(Map<OrderItemState, Long> stateCounts, OrderItemState state) {
        return stateCounts.getOrDefault(state, 0L);
    }

    public boolean isPaid() {
        return this.paymentDate != null;
    }

    /**
     * Settlement 정산 이벤트 발행 헬퍼
     */
    private void publishSettlementEvent(SettlementEventType eventType) {
        List<SettlementOrderItemDto> settlementItems = this.items.stream()
                .map(item -> item.toSettlementDto(eventType))
                .toList();

        publishEvent(new MarketOrderSettlementEvent(settlementItems));
        log.info("📊 Settlement 이벤트 발행: orderNumber={}, eventType={}, itemCount={}",
                orderNumber, eventType, settlementItems.size());
    }

    /** 이 주문이 재고에서 잡을 상품과 수량 */
    public List<StockOrderItemDto> getStockItems() {
        return toStockItems(this.items);
    }

    private List<StockOrderItemDto> toStockItems(List<OrderItem> targetItems) {
        Map<Long, Integer> quantityByProductId = new LinkedHashMap<>();
        for (OrderItem item : targetItems) {
            quantityByProductId.merge(item.getProductId(), item.getQuantity(), Integer::sum);
        }

        return quantityByProductId.entrySet().stream()
                .map(entry -> new StockOrderItemDto(entry.getKey(), entry.getValue()))
                .toList();
    }

    private void publishStockEvent(StockEventType eventType, List<OrderItem> targetItems) {
        List<StockOrderItemDto> stockItems = toStockItems(targetItems);

        if (stockItems.isEmpty()) {
            return;
        }

        publishEvent(new MarketOrderStockChangedEvent(this.orderNumber, eventType, stockItems));
        log.info("📦 재고 이벤트 발행: orderNumber={}, eventType={}, itemCount={}",
                orderNumber, eventType, stockItems.size());
    }

    public OrderDto toDto() {
        return new OrderDto(
                getId(),
                buyer.getId(),
                buyer.getName(),
                getOrderNumber(),
                getTotalSalePrice()
        );
    }

    public void assignIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public void applyCoupon(Long couponId, Long discountAmount) {
        if (this.state != OrderState.PENDING_STOCK || this.couponId != null
                || couponId == null || discountAmount == null || discountAmount <= 0
                || discountAmount > this.totalSalePrice) {
            throw new CustomException(ErrorCode.COUPON_NOT_APPLICABLE);
        }
        this.couponId = couponId;
        this.couponDiscountAmount = discountAmount;
        this.totalSalePrice -= discountAmount;
        this.totalDiscountAmount += discountAmount;
    }
}

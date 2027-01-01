package com.thock.back.market.in.idempotency;

import com.thock.back.shared.payment.dto.RefundResponseDto;
import com.thock.back.shared.payment.event.PaymentRefundCompletedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MarketInboundEventIdempotencyKeyResolverTest {

    private final MarketInboundEventIdempotencyKeyResolver resolver = new MarketInboundEventIdempotencyKeyResolver();

    @Test
    @DisplayName("주문과 금액이 같아도 refundId가 다르면 다른 환불이다")
    void refundsOfSameAmount_haveDifferentKeys() {
        assertThat(key("refund-1")).isEqualTo(key("refund-1")).isNotEqualTo(key("refund-2"));
    }

    @Test
    @DisplayName("refundId가 없던 때의 이벤트는 예전처럼 금액으로 구분한다")
    void oldEventWithoutRefundId_usesAmount() {
        assertThat(key(null)).isEqualTo("payment-refund-completed:ORDER-1:10000");
    }

    private String key(String refundId) {
        return resolver.paymentRefundCompleted(
                new PaymentRefundCompletedEvent(new RefundResponseDto(1L, "ORDER-1", 10_000L, refundId)));
    }
}

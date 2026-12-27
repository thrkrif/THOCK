package com.thock.back.payment.in.idempotency;

import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentInboundEventIdempotencyKeyResolverTest {

    private final PaymentInboundEventIdempotencyKeyResolver resolver = new PaymentInboundEventIdempotencyKeyResolver();

    @Test
    @DisplayName("환불 요청은 요청 ID로 구분하고, 키가 인박스 컬럼 길이(128자)를 넘지 않는다")
    void refundRequest_isIdentifiedById() {
        String key = keyOf("6f9b1c1e-4b0a-4a55-9d0e-2f0a3a1b7c11");

        assertThat(key).isEqualTo("market-order-payment-request-canceled:ORDER-20261228-0123456789AB:6f9b1c1e-4b0a-4a55-9d0e-2f0a3a1b7c11");
        assertThat(key.length()).isLessThanOrEqualTo(128);
    }

    @Test
    @DisplayName("요청 ID가 없던 때 발행된 이벤트는 예전 키를 그대로 쓴다")
    void refundRequestWithoutId_keepsOldKey() {
        assertThat(keyOf(null)).isEqualTo("market-order-payment-request-canceled:ORDER-20261228-0123456789AB:10000:단순 변심");
    }

    private String keyOf(String refundId) {
        return resolver.marketOrderPaymentRequestCanceled(new MarketOrderPaymentRequestCanceledEvent(
                new PaymentCancelRequestDto("ORDER-20261228-0123456789AB", "단순 변심", 10_000L, refundId)));
    }
}

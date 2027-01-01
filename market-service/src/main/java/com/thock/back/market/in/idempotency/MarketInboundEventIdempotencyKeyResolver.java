package com.thock.back.market.in.idempotency;

import com.thock.back.shared.member.event.MemberJoinedEvent;
import com.thock.back.shared.member.event.MemberModifiedEvent;
import com.thock.back.shared.payment.event.PaymentCompletedEvent;
import com.thock.back.shared.payment.event.PaymentFailedEvent;
import com.thock.back.shared.payment.event.PaymentRefundCompletedEvent;
import org.springframework.stereotype.Component;

@Component
public class MarketInboundEventIdempotencyKeyResolver {

    public String memberJoined(MemberJoinedEvent event) {
        return String.join(":",
                "member-joined",
                String.valueOf(event.member().id())
        );
    }

    public String memberModified(MemberModifiedEvent event) {
        return String.join(":",
                "member-modified",
                String.valueOf(event.member().id()),
                String.valueOf(event.member().updatedAt())
        );
    }

    public String paymentCompleted(PaymentCompletedEvent event) {
        return String.join(":",
                "payment-completed",
                event.payment().orderId(),
                String.valueOf(event.payment().id())
        );
    }

    public String paymentFailed(PaymentFailedEvent event) {
        return String.join(":",
                "payment-failed",
                event.payment().orderId(),
                String.valueOf(event.payment().id())
        );
    }

    /** 한 주문에서 같은 금액을 여러 번 환불할 수 있으므로 refundId로 구분한다. refundId가 없던 때의 이벤트는 금액으로 구분한다 */
    public String paymentRefundCompleted(PaymentRefundCompletedEvent event) {
        String refundId = event.dto().refundId();
        return String.join(":",
                "payment-refund-completed",
                event.dto().orderId(),
                refundId != null ? refundId : String.valueOf(event.dto().amount())
        );
    }
}

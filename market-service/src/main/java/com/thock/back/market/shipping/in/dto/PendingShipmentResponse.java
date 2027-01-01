package com.thock.back.market.shipping.in.dto;

import java.time.LocalDateTime;

/** 발송할 주문상품: 결제가 끝났고 아직 송장을 등록하지 않은 상품. 송장을 쓰는 데 필요한 값만 담는다. */
public record PendingShipmentResponse(Long orderItemId, Long orderId, String orderNumber,
                                      Long productId, String productName, Integer quantity,
                                      String buyerName, String zipCode, String baseAddress, String detailAddress,
                                      LocalDateTime paymentDate) {
}

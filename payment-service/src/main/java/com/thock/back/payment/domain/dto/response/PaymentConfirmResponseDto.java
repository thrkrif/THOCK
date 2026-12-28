package com.thock.back.payment.domain.dto.response;

import com.thock.back.payment.domain.PaymentStatus;

public record PaymentConfirmResponseDto(
        String orderId,
        PaymentStatus status
) {}

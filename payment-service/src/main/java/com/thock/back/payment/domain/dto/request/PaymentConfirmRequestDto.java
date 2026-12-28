package com.thock.back.payment.domain.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Getter;

@AllArgsConstructor
@Getter
public class PaymentConfirmRequestDto {
    @NotBlank
    private String paymentKey;
    // 토스 결제창에 보낸 주문 번호. 우리 주문 번호 뒤에 구분값이 붙어 있을 수 있다
    @NotBlank
    private String orderId;
    @NotNull
    private Long amount;
}

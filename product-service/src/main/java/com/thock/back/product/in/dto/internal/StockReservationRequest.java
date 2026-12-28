package com.thock.back.product.in.dto.internal;

import com.thock.back.shared.market.dto.StockOrderItemDto;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

public record StockReservationRequest(
        @NotBlank String orderNumber,
        @NotEmpty List<StockOrderItemDto> items
) {
}

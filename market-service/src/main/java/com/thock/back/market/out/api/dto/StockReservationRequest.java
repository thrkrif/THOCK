package com.thock.back.market.out.api.dto;

import com.thock.back.shared.market.dto.StockOrderItemDto;

import java.util.List;

public record StockReservationRequest(String orderNumber, List<StockOrderItemDto> items) {
}

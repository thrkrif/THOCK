package com.thock.back.product.in;

import com.thock.back.product.app.ProductStockService;
import com.thock.back.product.in.dto.internal.StockReservationRequest;
import com.thock.back.product.in.dto.internal.StockReservationResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/products/internal/reservations")
@RequiredArgsConstructor
@Tag(name = "product-stock-controller", description = "재고 예약 내부 API")
public class ProductStockController {

    private final ProductStockService productStockService;

    @Operation(
            summary = "주문의 재고 예약(내부용)",
            description = "주문에 담긴 상품을 모두 예약하거나 하나도 예약하지 않습니다. 이미 예약한 주문이면 다시 예약하지 않고 같은 결과를 돌려줍니다."
    )
    @PostMapping
    public StockReservationResponse reserve(@RequestBody @Valid StockReservationRequest request) {
        return productStockService.reserve(request.orderNumber(), request.items());
    }
}

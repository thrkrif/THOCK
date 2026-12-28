package com.thock.back.market.out.client;

import com.thock.back.market.out.api.dto.ProductInfo;
import com.thock.back.market.out.api.dto.StockReservationRequest;
import com.thock.back.market.out.api.dto.StockReservationResult;
import com.thock.back.market.out.client.fallback.ProductClientFallbackFactory;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

@FeignClient(
        name = "product-client",
        url = "${custom.global.productServiceUrl}/api/v1/products/internal",
        fallbackFactory = ProductClientFallbackFactory.class
)
public interface ProductClient {

    @PostMapping("/list")
    List<ProductInfo> getProducts(@RequestBody List<Long> productIds);

    /** 응답이 없으면 FeignConfig의 Retryer가 다시 보낸다. product는 같은 주문을 한 번만 예약한다 */
    @PostMapping("/reservations")
    StockReservationResult reserveStock(@RequestBody StockReservationRequest request);
}

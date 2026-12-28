package com.thock.back.product.in.dto.internal;

import com.thock.back.product.domain.entity.Product;

// 장바구니에 담은 상품들에 대한 상세정보. stock은 다른 주문이 예약한 수량을 뺀, 지금 주문할 수 있는 재고다
public record ProductInternalResponse (
        Long id,
        Long sellerId,
        String name,
        String imageUrl,
        Long price,
        Long salePrice,
        Integer stock,
        String state
) {
    public ProductInternalResponse(Product product) {
        this(
                product.getId(),
                product.getSellerId(),
                product.getName(),
                product.getImageUrl(),
                product.getPrice(),
                product.getSalePrice(),
                product.getAvailableStock(),
                product.getState().name()
        );
    }
}
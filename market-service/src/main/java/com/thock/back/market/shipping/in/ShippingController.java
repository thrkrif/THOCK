package com.thock.back.market.shipping.in;

import com.thock.back.global.security.AuthUser;
import com.thock.back.global.security.AuthenticatedUser;
import com.thock.back.market.in.support.CreatedAtPageables;
import com.thock.back.market.shipping.app.ShippingService;
import com.thock.back.market.shipping.in.dto.PendingShipmentResponse;
import com.thock.back.market.shipping.in.dto.ShipmentCreateRequest;
import com.thock.back.market.shipping.in.dto.ShipmentResponse;
import com.thock.back.market.shipping.in.dto.ShipmentStatusUpdateRequest;
import com.thock.back.market.shipping.in.dto.ShipmentTrackingUpdateRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/shipments")
@Tag(name = "shipping-controller", description = "배송 생성 및 추적 API")
public class ShippingController {
    private final ShippingService shippingService;

    @PostMapping
    public ResponseEntity<ShipmentResponse> create(@AuthUser AuthenticatedUser user,
                                                   @Valid @RequestBody ShipmentCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(shippingService.create(user.memberId(), user.role(), request));
    }

    @Operation(
            summary = "내 배송 목록 조회",
            description = "관리자는 전체, 판매자는 본인 판매분 배송을 페이지 단위로 조회합니다. 구매자는 403 이며, 택배사·송장번호는 주문 상세(GET /api/v1/orders/{orderId})에서 확인합니다. " +
                    "정렬은 sort=createdAt,desc(최신순, 기본) 또는 sort=createdAt,asc(오래된순)만 허용하며, 그 밖의 값은 최신순으로 처리합니다. " +
                    "size 는 최대 50 입니다."
    )
    @GetMapping("/me")
    public ResponseEntity<Page<ShipmentResponse>> findMine(
            @AuthUser AuthenticatedUser user,
            @ParameterObject @PageableDefault(size = 10, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return ResponseEntity.ok(shippingService.findMine(
                user.memberId(), user.role(), CreatedAtPageables.withAllowedSort(pageable)));
    }

    @Operation(
            summary = "발송할 주문상품 목록 조회",
            description = "결제가 끝났고 아직 송장을 등록하지 않은 주문상품을 먼저 주문한 순서로 조회합니다. 관리자는 전체, 판매자는 본인 판매분이며 구매자는 403 입니다. " +
                    "응답의 orderItemId 로 배송을 등록(POST /api/v1/shipments)하면 목록에서 빠집니다. size 는 최대 50 이고 sort 는 무시합니다."
    )
    @GetMapping("/pending")
    public ResponseEntity<Page<PendingShipmentResponse>> findPending(
            @AuthUser AuthenticatedUser user,
            @ParameterObject @PageableDefault(size = 10) Pageable pageable) {
        int size = Math.min(pageable.getPageSize(), CreatedAtPageables.MAX_PAGE_SIZE);
        return ResponseEntity.ok(shippingService.findPending(
                user.memberId(), user.role(), PageRequest.of(pageable.getPageNumber(), size)));
    }

    @GetMapping("/{shipmentId}")
    public ResponseEntity<ShipmentResponse> findOne(@AuthUser AuthenticatedUser user,
                                                    @PathVariable Long shipmentId) {
        return ResponseEntity.ok(shippingService.findOne(user.memberId(), user.role(), shipmentId));
    }

    @PatchMapping("/{shipmentId}/status")
    public ResponseEntity<ShipmentResponse> changeStatus(@AuthUser AuthenticatedUser user,
                                                          @PathVariable Long shipmentId,
                                                          @Valid @RequestBody ShipmentStatusUpdateRequest request) {
        return ResponseEntity.ok(shippingService.changeStatus(
                user.memberId(), user.role(), shipmentId, request.status()));
    }

    @PatchMapping("/{shipmentId}/tracking")
    public ResponseEntity<ShipmentResponse> updateTracking(@AuthUser AuthenticatedUser user,
                                                            @PathVariable Long shipmentId,
                                                            @Valid @RequestBody ShipmentTrackingUpdateRequest request) {
        return ResponseEntity.ok(shippingService.updateTracking(
                user.memberId(), user.role(), shipmentId, request));
    }
}

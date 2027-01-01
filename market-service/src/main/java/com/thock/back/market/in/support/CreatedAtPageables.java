package com.thock.back.market.in.support;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/**
 * 목록 API 의 페이지/정렬 제한. [M2] 내 주문 목록, [M4] 배송 목록에서 쓴다.
 *
 * 정렬은 생성일(createdAt) 최신순/오래된순만 허용한다. (buyer_id, created_at), (seller_id, created_at), (created_at) 인덱스를
 * 앞·뒤로 읽어 filesort 없이 처리되는 정렬이 이것뿐이라서다. 같은 시각 행의 순서가 페이지마다 바뀌지 않도록 id 를 같은 방향으로 덧붙인다
 * (InnoDB 보조 인덱스는 PK 를 끝에 포함하므로 (…, created_at, id) 순서로 읽힌다).
 * 그 밖의 정렬 요청은 무시하고 최신순을 쓴다. 정렬 옵션을 늘리려면 해당 정렬용 인덱스를 먼저 만들고 여기에 추가한다.
 */
public final class CreatedAtPageables {

    public static final int MAX_PAGE_SIZE = 50;
    private static final String CREATED_AT = "createdAt";

    private CreatedAtPageables() {
    }

    public static Pageable withAllowedSort(Pageable pageable) {
        Sort.Direction direction = pageable.getSort().stream()
                .filter(order -> CREATED_AT.equals(order.getProperty()))
                .map(Sort.Order::getDirection)
                .findFirst()
                .orElse(Sort.Direction.DESC);
        int size = Math.min(pageable.getPageSize(), MAX_PAGE_SIZE);
        return PageRequest.of(pageable.getPageNumber(), size, Sort.by(direction, CREATED_AT, "id"));
    }
}

package com.thock.back.market.in.support;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;

class CreatedAtPageablesTest {

    @Test
    void 최신순_요청은_createdAt_id_내림차순() {
        Pageable result = CreatedAtPageables.withAllowedSort(
                PageRequest.of(2, 10, Sort.by(Sort.Direction.DESC, "createdAt")));

        assertThat(result.getPageNumber()).isEqualTo(2);
        assertThat(result.getPageSize()).isEqualTo(10);
        assertThat(result.getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt", "id"));
    }

    @Test
    void 오래된순_요청은_createdAt_id_오름차순() {
        Pageable result = CreatedAtPageables.withAllowedSort(
                PageRequest.of(0, 10, Sort.by(Sort.Direction.ASC, "createdAt")));

        assertThat(result.getSort()).isEqualTo(Sort.by(Sort.Direction.ASC, "createdAt", "id"));
    }

    @Test
    void 허용하지_않은_정렬은_최신순으로_바꾼다() {
        Pageable result = CreatedAtPageables.withAllowedSort(
                PageRequest.of(0, 10, Sort.by(Sort.Direction.ASC, "totalSalePrice")));

        assertThat(result.getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt", "id"));
    }

    @Test
    void 페이지_크기는_최대값으로_제한한다() {
        Pageable result = CreatedAtPageables.withAllowedSort(PageRequest.of(0, 2000));

        assertThat(result.getPageSize()).isEqualTo(CreatedAtPageables.MAX_PAGE_SIZE);
    }
}

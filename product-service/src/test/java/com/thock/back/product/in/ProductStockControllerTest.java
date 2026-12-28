package com.thock.back.product.in;

import com.thock.back.product.app.ProductStockService;
import com.thock.back.product.in.dto.internal.StockReservationResponse;
import com.thock.back.shared.market.dto.StockOrderItemDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "SECURITY_SERVICE_INTERNAL_SECRET=test-secret")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProductStockControllerTest {

    @Autowired
    private MockMvc mockMvc;
    @MockitoBean
    private ProductStockService productStockService;

    @Test
    @DisplayName("재고가 부족해도 200으로 답하고 부족한 상품을 알려 준다")
    void outOfStock_isReturnedAsResult() throws Exception {
        when(productStockService.reserve("ORDER-1", List.of(new StockOrderItemDto(7L, 2))))
                .thenReturn(new StockReservationResponse(false, List.of(7L)));

        mockMvc.perform(reserveRequest().header("X-Internal-Auth", "test-secret"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"reserved\": false, \"outOfStockProductIds\": [7]}"));
    }

    @Test
    @DisplayName("내부 인증 헤더가 없으면 예약할 수 없다")
    void withoutInternalSecret_isRejected() throws Exception {
        mockMvc.perform(reserveRequest()).andExpect(status().is4xxClientError());

        verify(productStockService, never()).reserve(any(), any());
    }

    private MockHttpServletRequestBuilder reserveRequest() {
        return post("/api/v1/products/internal/reservations")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"orderNumber\": \"ORDER-1\", \"items\": [{\"productId\": 7, \"quantity\": 2}]}");
    }
}

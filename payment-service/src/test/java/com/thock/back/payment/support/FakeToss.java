package com.thock.back.payment.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 토스 결제 API 대역. 요청받은 금액을 그대로 승인하거나 취소하고, 그 금액을 기록한다.
 */
public class FakeToss {

    private final MockWebServer server = new MockWebServer();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Long> approvedAmounts = new CopyOnWriteArrayList<>();
    private final List<Long> canceledAmounts = new CopyOnWriteArrayList<>();
    private volatile Runnable onRequest = () -> { };

    public void start() throws IOException {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                try {
                    onRequest.run();
                    JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
                    return request.getPath().endsWith("/confirm") ? approve(body) : cancel(body);
                } catch (Exception e) {
                    return new MockResponse().setResponseCode(500);
                }
            }
        });
        server.start();
    }

    public void shutdown() throws IOException {
        server.shutdown();
    }

    public void reset() {
        approvedAmounts.clear();
        canceledAmounts.clear();
        onRequest = () -> { };
    }

    public String baseUrl() {
        return "http://localhost:" + server.getPort();
    }

    /** 요청을 받은 순간 실행할 동작. 우리 서버가 응답을 기다리는 동안의 상태를 확인할 때 쓴다. */
    public void onRequest(Runnable action) {
        this.onRequest = action;
    }

    public List<Long> approvedAmounts() {
        return approvedAmounts;
    }

    public List<Long> canceledAmounts() {
        return canceledAmounts;
    }

    private MockResponse approve(JsonNode body) throws IOException {
        long amount = body.get("amount").asLong();
        approvedAmounts.add(amount);
        return json(Map.of(
                "paymentKey", body.get("paymentKey").asText(),
                "orderId", body.get("orderId").asText(),
                "totalAmount", amount,
                "status", "DONE"));
    }

    private MockResponse cancel(JsonNode body) throws IOException {
        long amount = body.get("cancelAmount").asLong();
        canceledAmounts.add(amount);
        return json(Map.of(
                "status", "CANCELED",
                "cancels", List.of(Map.of("cancelAmount", amount))));
    }

    private MockResponse json(Object body) throws IOException {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(objectMapper.writeValueAsString(body));
    }
}

package com.thock.back.payment.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 토스 결제 API 대역. 요청받은 금액을 그대로 승인하거나 취소하고, 그 금액을 기록한다.
 * 실제 토스처럼 같은 멱등키로 온 승인 요청에는 첫 응답을 그대로 돌려준다.
 */
public class FakeToss {

    private final MockWebServer server = new MockWebServer();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Long> approvedAmounts = new CopyOnWriteArrayList<>();
    private final List<Long> canceledAmounts = new CopyOnWriteArrayList<>();
    private final List<String> confirmedOrderNumbers = new CopyOnWriteArrayList<>();
    private final Map<String, Map<String, Object>> payments = new ConcurrentHashMap<>(); // 결제 키별 결제 객체
    private final Map<String, MockResponse> firstResponses = new ConcurrentHashMap<>();  // 멱등키별 첫 승인 응답
    private volatile Runnable onRequest = () -> { };
    private volatile MockResponse nextConfirmError;
    private volatile boolean loseNextConfirmResponse;

    public void start() throws IOException {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                try {
                    onRequest.run();
                    if ("GET".equals(request.getMethod())) {
                        return find(request.getRequestUrl().pathSegments().get(2));
                    }
                    JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
                    return request.getPath().endsWith("/confirm")
                            ? confirm(request.getHeader("Idempotency-Key"), body)
                            : cancel(body);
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
        confirmedOrderNumbers.clear();
        payments.clear();
        firstResponses.clear();
        onRequest = () -> { };
        nextConfirmError = null;
        loseNextConfirmResponse = false;
    }

    public String baseUrl() {
        return "http://localhost:" + server.getPort();
    }

    /** 요청을 받은 순간 실행할 동작. 우리 서버가 응답을 기다리는 동안의 상태를 확인할 때 쓴다. */
    public void onRequest(Runnable action) {
        this.onRequest = action;
    }

    /** 다음 승인 요청을 승인하지 않고 오류로 응답한다. */
    public void failNextConfirm(int httpStatus, String code) {
        nextConfirmError = json(Map.of("code", code, "message", "승인 실패")).setResponseCode(httpStatus);
    }

    /** 다음 승인 요청을 승인한 뒤 응답 없이 연결을 끊는다. */
    public void loseNextConfirmResponse() {
        loseNextConfirmResponse = true;
    }

    /** 조회했을 때 돌려줄 결제를 넣는다. */
    public void givenPayment(String paymentKey, String orderNumber, long amount, String status) {
        // 실제 응답에는 우리가 쓰지 않는 필드가 더 많다
        payments.put(paymentKey, Map.of("paymentKey", paymentKey, "orderId", orderNumber, "totalAmount", amount,
                "status", status, "method", "카드", "card", Map.of("amount", amount)));
    }

    public List<Long> approvedAmounts() {
        return approvedAmounts;
    }

    public List<Long> canceledAmounts() {
        return canceledAmounts;
    }

    /** 승인을 요청받은 주문 번호. 거절한 요청도 포함한다. */
    public List<String> confirmedOrderNumbers() {
        return confirmedOrderNumbers;
    }

    private MockResponse confirm(String idempotencyKey, JsonNode body) {
        if (nextConfirmError == null && firstResponses.containsKey(idempotencyKey)) {
            return firstResponses.get(idempotencyKey).clone();
        }
        String orderNumber = body.get("orderId").asText();
        confirmedOrderNumbers.add(orderNumber);

        if (nextConfirmError != null) {
            MockResponse error = nextConfirmError;
            nextConfirmError = null;
            return error;
        }
        String paymentKey = body.get("paymentKey").asText();
        long amount = body.get("amount").asLong();
        approvedAmounts.add(amount);
        givenPayment(paymentKey, orderNumber, amount, "DONE");
        MockResponse approved = json(payments.get(paymentKey));
        firstResponses.put(idempotencyKey, approved);

        if (loseNextConfirmResponse) {
            loseNextConfirmResponse = false;
            return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        return approved.clone();
    }

    private MockResponse find(String paymentKey) {
        return payments.containsKey(paymentKey)
                ? json(payments.get(paymentKey))
                : json(Map.of("code", "NOT_FOUND_PAYMENT", "message", "존재하지 않는 결제 정보 입니다.")).setResponseCode(404);
    }

    private MockResponse cancel(JsonNode body) {
        long amount = body.get("cancelAmount").asLong();
        canceledAmounts.add(amount);
        return json(Map.of(
                "status", "CANCELED",
                "cancels", List.of(Map.of("cancelAmount", amount))));
    }

    private MockResponse json(Object body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(objectMapper.valueToTree(body).toString());
    }
}

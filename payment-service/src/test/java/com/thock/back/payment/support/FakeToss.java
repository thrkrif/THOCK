package com.thock.back.payment.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 토스 결제 API 대역. 요청받은 금액을 그대로 승인하거나 취소하고, 그 금액을 기록한다.
 * 실제 토스처럼 같은 멱등키로 온 요청에는 첫 응답을 그대로 돌려주고, 남은 금액보다 많이 취소하지 않는다.
 */
public class FakeToss {

    private final MockWebServer server = new MockWebServer();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Long> approvedAmounts = new CopyOnWriteArrayList<>();
    private final List<Long> canceledAmounts = new CopyOnWriteArrayList<>();
    private final List<String> confirmedOrderNumbers = new CopyOnWriteArrayList<>();
    private final List<RecordedCancel> cancelRequests = new CopyOnWriteArrayList<>();
    private final Map<String, Map<String, Object>> payments = new ConcurrentHashMap<>(); // 결제 키별 결제 객체
    private final Map<String, MockResponse> firstResponses = new ConcurrentHashMap<>();  // 멱등키별 첫 응답
    private volatile Runnable onRequest = () -> { };
    private volatile MockResponse nextError;
    private volatile MockResponse nextFindError;
    private volatile boolean loseNextRequest;
    private volatile boolean loseNextResponse;

    /** 취소를 요청받은 내용. 처리하지 않은 요청도 포함한다. */
    public record RecordedCancel(String idempotencyKey, long amount, String reason) { }

    public FakeToss() {
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                try {
                    onRequest.run();
                    return handle(request);
                } catch (Exception e) {
                    return new MockResponse().setResponseCode(500);
                }
            }
        });
        try {
            server.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void reset() {
        approvedAmounts.clear();
        canceledAmounts.clear();
        confirmedOrderNumbers.clear();
        cancelRequests.clear();
        payments.clear();
        firstResponses.clear();
        onRequest = () -> { };
        nextError = null;
        nextFindError = null;
        loseNextRequest = false;
        loseNextResponse = false;
    }

    public String baseUrl() {
        return "http://localhost:" + server.getPort();
    }

    /** 요청을 받은 순간 실행할 동작. 우리 서버가 응답을 기다리는 동안의 상태를 확인할 때 쓴다. */
    public void onRequest(Runnable action) {
        this.onRequest = action;
    }

    /** 다음 승인이나 취소 요청을 처리하지 않고 오류로 응답한다. */
    public void failNext(int httpStatus, String code) {
        nextError = error(httpStatus, code);
    }

    /** 다음 조회에 오류로 응답한다. */
    public void failNextFind(int httpStatus, String code) {
        nextFindError = error(httpStatus, code);
    }

    /** 다음 승인이나 취소 요청을 처리하지 않고 연결을 끊는다. */
    public void loseNextRequest() {
        loseNextRequest = true;
    }

    /** 다음 승인이나 취소 요청을 처리한 뒤 응답 없이 연결을 끊는다. */
    public void loseNextResponse() {
        loseNextResponse = true;
    }

    /** 조회했을 때 돌려줄 결제를 넣는다. */
    public void givenPayment(String paymentKey, String orderNumber, long amount, String status) {
        putPayment(paymentKey, orderNumber, amount, amount, status);
    }

    /** 우리 서버를 거치지 않고 취소한다. 상점 관리자에서 직접 취소한 것과 같다. */
    public void cancelOutside(String paymentKey, long amount) {
        Map<String, Object> payment = payments.get(paymentKey);
        long balance = (long) payment.get("balanceAmount") - amount;
        putPayment(paymentKey, (String) payment.get("orderId"), (long) payment.get("totalAmount"), balance,
                balance == 0 ? "CANCELED" : "PARTIAL_CANCELED");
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

    public List<RecordedCancel> cancelRequests() {
        return cancelRequests;
    }

    private MockResponse handle(RecordedRequest request) throws IOException {
        String target = request.getRequestUrl().pathSegments().get(2); // /v1/payments/{confirm 또는 결제 키}
        if ("GET".equals(request.getMethod())) {
            return find(target);
        }
        String idempotencyKey = request.getHeader("Idempotency-Key");
        JsonNode body = objectMapper.readTree(request.getBody().readUtf8());
        boolean confirm = target.equals("confirm");
        if (!confirm) {
            cancelRequests.add(new RecordedCancel(idempotencyKey, body.get("cancelAmount").asLong(), body.get("cancelReason").asText()));
        }
        if (loseNextRequest) {
            loseNextRequest = false;
            return disconnect();
        }
        MockResponse error = nextError;
        nextError = null;
        if (error == null && firstResponses.containsKey(idempotencyKey)) {
            return firstResponses.get(idempotencyKey).clone();
        }
        if (confirm) {
            confirmedOrderNumbers.add(body.get("orderId").asText());
        }
        MockResponse response = error != null ? error : confirm ? confirm(body) : cancel(target, body.get("cancelAmount").asLong());
        firstResponses.putIfAbsent(idempotencyKey, response);
        if (loseNextResponse) {
            loseNextResponse = false;
            return disconnect();
        }
        return response.clone();
    }

    private MockResponse confirm(JsonNode body) {
        String paymentKey = body.get("paymentKey").asText();
        long amount = body.get("amount").asLong();
        approvedAmounts.add(amount);
        givenPayment(paymentKey, body.get("orderId").asText(), amount, "DONE");
        return json(payments.get(paymentKey));
    }

    private MockResponse cancel(String paymentKey, long amount) {
        if ((long) payments.get(paymentKey).get("balanceAmount") < amount) {
            return error(403, "NOT_CANCELABLE_AMOUNT");
        }
        canceledAmounts.add(amount);
        cancelOutside(paymentKey, amount);
        return json(payments.get(paymentKey));
    }

    private MockResponse find(String paymentKey) {
        MockResponse error = nextFindError;
        nextFindError = null;
        if (error != null) {
            return error;
        }
        return payments.containsKey(paymentKey) ? json(payments.get(paymentKey)) : error(404, "NOT_FOUND_PAYMENT");
    }

    private void putPayment(String paymentKey, String orderNumber, long amount, long balance, String status) {
        // 실제 응답에는 우리가 쓰지 않는 필드가 더 많다
        payments.put(paymentKey, Map.of("paymentKey", paymentKey, "orderId", orderNumber, "totalAmount", amount,
                "balanceAmount", balance, "status", status, "method", "카드", "card", Map.of("amount", amount)));
    }

    private MockResponse error(int httpStatus, String code) {
        return json(Map.of("code", code, "message", "오류")).setResponseCode(httpStatus);
    }

    private MockResponse disconnect() {
        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
    }

    private MockResponse json(Object body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(objectMapper.valueToTree(body).toString());
    }
}

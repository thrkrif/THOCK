package com.thock.back.payment.out.client;

import com.thock.back.payment.out.client.PgPaymentResult.Status;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 토스 응답을 "됐다 / 되지 않았다 / 모른다"로 나누는 기준을 확인한다.
 * 모르는 결과를 되지 않은 것으로 판단하면 돈이 나간 결제를 되돌리거나 같은 돈을 두 번 취소하게 된다.
 */
class TossPaymentClientTest {

    private final MockWebServer server = new MockWebServer();
    private TossPaymentClient client;

    @BeforeEach
    void setUp() throws IOException {
        server.start();
        client = new TossPaymentClient("http://localhost:" + server.getPort(), "test-key", Duration.ofMillis(300));
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    @DisplayName("승인 요청에 결제 키를 멱등키로 보내고, 승인된 주문 번호와 금액을 돌려준다")
    void confirm_approved() throws Exception {
        server.enqueue(json(200, """
                {"status": "DONE", "orderId": "ORDER-1", "totalAmount": 10000, "paymentKey": "key", "card": {"amount": 10000}}
                """));

        PgPaymentResult result = client.confirm("key", "ORDER-1", 10_000L);

        assertThat(result.status()).isEqualTo(Status.APPROVED);
        assertThat(result.pgOrderNumber()).isEqualTo("ORDER-1");
        assertThat(result.amount()).isEqualTo(10_000L);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/v1/payments/confirm");
        assertThat(request.getHeader("Idempotency-Key")).isEqualTo("key");
        assertThat(request.getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo(String.valueOf(request.getBodySize()));
        assertThat(request.getHeader(HttpHeaders.AUTHORIZATION))
                .isEqualTo("Basic " + Base64.getEncoder().encodeToString("test-key:".getBytes(StandardCharsets.UTF_8)));
    }

    @ParameterizedTest(name = "{0} {1} -> {2}")
    @CsvSource({
            "403, REJECT_CARD_PAYMENT, NOT_APPROVED",
            "401, UNAUTHORIZED_KEY, NOT_APPROVED",
            "404, NOT_FOUND_PAYMENT_SESSION, NOT_APPROVED",
            "400, ALREADY_PROCESSED_PAYMENT, UNKNOWN",
            "400, ALREADY_PROCESSING_REQUEST, UNKNOWN",
            "409, IDEMPOTENT_REQUEST_PROCESSING, UNKNOWN",
            "500, FAILED_INTERNAL_SYSTEM_PROCESSING, UNKNOWN",
    })
    @DisplayName("승인 오류 중 거절만 승인되지 않은 것으로 본다")
    void confirm_error(int httpStatus, String code, Status expected) {
        server.enqueue(error(httpStatus, code));

        assertThat(client.confirm("key", "ORDER-1", 10_000L).status()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "DONE, APPROVED",
            "ABORTED, NOT_APPROVED",
            "EXPIRED, NOT_APPROVED",
            "CANCELED, NOT_APPROVED",
            "READY, NOT_YET",
            "IN_PROGRESS, NOT_YET",
            "PARTIAL_CANCELED, UNKNOWN",
    })
    @DisplayName("조회한 결제 상태를 나눈다")
    void find_byStatus(String tossStatus, Status expected) throws Exception {
        server.enqueue(json(200, """
                {"status": "%s", "orderId": "ORDER-1", "totalAmount": 10000}
                """.formatted(tossStatus)));

        assertThat(client.find("key").status()).isEqualTo(expected);
        assertThat(server.takeRequest().getPath()).isEqualTo("/v1/payments/key");
    }

    @ParameterizedTest(name = "{0} {1} -> {2}")
    @CsvSource({
            "404, NOT_FOUND_PAYMENT, NOT_APPROVED",
            "401, UNAUTHORIZED_KEY, UNKNOWN",
            "403, FORBIDDEN_CONSECUTIVE_REQUEST, UNKNOWN",
            "500, FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING, UNKNOWN",
    })
    @DisplayName("조회 오류 중 결제가 없다는 응답만 승인되지 않은 것으로 본다")
    void find_error(int httpStatus, String code, Status expected) {
        server.enqueue(error(httpStatus, code));

        assertThat(client.find("key").status()).isEqualTo(expected);
    }

    @Test
    @DisplayName("조회하면 취소하고 남은 금액도 돌려준다")
    void find_balance() {
        server.enqueue(json(200, """
                {"status": "PARTIAL_CANCELED", "orderId": "ORDER-1", "totalAmount": 10000, "balanceAmount": 7000}
                """));
        server.enqueue(error(500, "FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING"));

        assertThat(client.find("key").balance()).isEqualTo(7_000L);
        assertThat(client.find("key").balance()).isNull();
    }

    @Test
    @DisplayName("취소 요청에 금액, 사유, 멱등키를 보낸다")
    void cancel_success() throws Exception {
        server.enqueue(json(200, """
                {"status": "PARTIAL_CANCELED", "orderId": "ORDER-1", "totalAmount": 10000, "balanceAmount": 7000}
                """));

        assertThat(client.cancel("key", 3_000L, "단순 변심", "refund-1").status()).isEqualTo(PgCancelResult.Status.CANCELED);

        RecordedRequest request = server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/v1/payments/key/cancel");
        assertThat(request.getHeader("Idempotency-Key")).isEqualTo("refund-1");
        assertThat(request.getBody().readUtf8()).contains("\"cancelAmount\":3000", "\"cancelReason\":\"단순 변심\"");
    }

    @ParameterizedTest(name = "{0} {1} -> {2}")
    @CsvSource({
            "403, NOT_CANCELABLE_AMOUNT, FAILED",
            "400, PROVIDER_ERROR, FAILED",
            "500, FAILED_REFUND_PROCESS, FAILED",
            "409, IDEMPOTENT_REQUEST_PROCESSING, UNKNOWN",
    })
    @DisplayName("취소 오류 중 앞선 요청을 처리하고 있다는 응답만 결과를 모르는 것으로 본다")
    void cancel_error(int httpStatus, String code, PgCancelResult.Status expected) {
        server.enqueue(error(httpStatus, code));

        assertThat(client.cancel("key", 3_000L, "단순 변심", "refund-1").status()).isEqualTo(expected);
    }

    @Test
    @DisplayName("응답이 제한 시간 안에 오지 않거나, 끊기거나, 읽을 수 없으면 결과를 모르는 것으로 본다")
    void unreadableResponse_isUnknown() {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        server.enqueue(new MockResponse().setResponseCode(403).setHeader(HttpHeaders.CONTENT_TYPE, "text/html").setBody("<html>"));
        server.enqueue(new MockResponse().setResponseCode(200));

        for (int i = 0; i < 4; i++) {
            assertThat(client.confirm("key", "ORDER-1", 10_000L).status()).isEqualTo(Status.UNKNOWN);
        }
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        assertThat(client.cancel("key", 3_000L, "단순 변심", "refund-1").status()).isEqualTo(PgCancelResult.Status.UNKNOWN);
        assertThat(server.getRequestCount()).isEqualTo(5);
    }

    @Test
    @Timeout(5)
    @DisplayName("응답 본문이 오다가 멈춰도 계속 기다리지 않고 결과를 모르는 것으로 본다")
    void stalledBody_isUnknown() {
        server.enqueue(json(200, """
                {"status": "DONE", "orderId": "ORDER-1", "totalAmount": 10000}
                """).throttleBody(10, 1, TimeUnit.SECONDS));

        assertThat(client.confirm("key", "ORDER-1", 10_000L).status()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    @DisplayName("연결 시간이 초과된 승인 요청도 전달되지 않았으므로 승인되지 않은 것으로 본다")
    void connectTimeout_isNotApproved() throws IOException {
        // 받아 주지 않는 대기열을 가득 채워, 새 연결이 응답을 받지 못하게 한다
        try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            List<SocketChannel> waiting = new ArrayList<>();
            try {
                for (int i = 0; i < 20; i++) {
                    SocketChannel channel = SocketChannel.open();
                    waiting.add(channel);
                    channel.configureBlocking(false);
                    channel.connect(busy.getLocalSocketAddress());
                }
                TossPaymentClient blocked = new TossPaymentClient(
                        "http://127.0.0.1:" + busy.getLocalPort(), "test-key", Duration.ofSeconds(10));

                PgPaymentResult result = blocked.confirm("key", "ORDER-1", 10_000L);

                assertThat(result.status()).as(result.toString()).isEqualTo(Status.NOT_APPROVED);
            } finally {
                for (SocketChannel channel : waiting) {
                    channel.close();
                }
            }
        }
    }

    @Test
    @DisplayName("연결하지 못한 승인 요청은 전달되지 않았으므로 승인되지 않은 것으로 보고, 조회는 결과를 모르는 것으로 본다")
    void connectionFailure() throws IOException {
        server.shutdown();

        assertThat(client.confirm("key", "ORDER-1", 10_000L).status()).isEqualTo(Status.NOT_APPROVED);
        assertThat(client.find("key").status()).isEqualTo(Status.UNKNOWN);
    }

    private MockResponse error(int httpStatus, String code) {
        return json(httpStatus, """
                {"code": "%s", "message": "오류"}
                """.formatted(code));
    }

    private MockResponse json(int httpStatus, String body) {
        return new MockResponse()
                .setResponseCode(httpStatus)
                .setHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .setBody(body);
    }
}

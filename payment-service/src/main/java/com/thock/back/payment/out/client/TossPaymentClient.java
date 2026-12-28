package com.thock.back.payment.out.client;

import com.thock.back.payment.domain.dto.response.TossErrorResponseDto;
import com.thock.back.payment.out.client.PgPaymentResult.Status;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 토스페이먼츠 결제 승인, 조회, 취소.
 * 응답을 받지 못해도 예외를 던지지 않고 UNKNOWN을 돌려준다. 돈이 움직였는지 모르는 상황을 호출하는 쪽이 반드시 다루게 하기 위해서다.
 */
@Component
public class TossPaymentClient {

    private static final int CONNECT_TIMEOUT_MILLIS = 3_000;
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    // 같은 멱등키로 먼저 보낸 요청을 토스가 아직 처리하고 있다
    private static final String STILL_PROCESSING = "IDEMPOTENT_REQUEST_PROCESSING";

    // 4xx지만 거절이 아닌 코드. 이미 승인됐거나 처리 중이라는 뜻이므로 결과를 조회해야 한다
    private static final Set<String> NOT_REJECTIONS = Set.of(
            "ALREADY_PROCESSED_PAYMENT", "ALREADY_PROCESSING_REQUEST", STILL_PROCESSING);

    private final WebClient webClient;

    public TossPaymentClient(
            @Value("${custom.payment.toss.baseUrl:https://api.tosspayments.com}") String baseUrl,
            @Value("${custom.payment.toss.payments.secretKey}") String secretKey,
            // 프론트가 15초까지 기다리므로, 연결 시간을 더해도 그 전에 응답할 수 있게 한다
            @Value("${custom.payment.toss.response-timeout:10s}") Duration responseTimeout) {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MILLIS)
                .responseTimeout(responseTimeout);
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeaders(headers -> headers.setBasicAuth(secretKey, ""))
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    /** 결제를 승인한다. */
    public PgPaymentResult confirm(String paymentKey, String pgOrderNumber, Long amount) {
        WebClient.RequestHeadersSpec<?> request = webClient.post()
                .uri("/v1/payments/confirm")
                // 토스는 같은 키로 온 요청에 첫 응답을 그대로 돌려준다. 결제 키는 결제창을 열 때마다 새로 발급된다
                .header(IDEMPOTENCY_KEY, paymentKey)
                .bodyValue(Map.of("paymentKey", paymentKey, "orderId", pgOrderNumber, "amount", amount));
        try {
            return send(request, TossPayment::toResult, (status, error) -> PgPaymentResult.withoutPayment(
                    status.is4xxClientError() && !NOT_REJECTIONS.contains(error.code()) ? Status.NOT_APPROVED : Status.UNKNOWN,
                    reason(error)));
        } catch (RuntimeException e) {
            // 연결하지 못했다면 승인 요청이 전달되지 않았다
            boolean neverSent = e.getCause() instanceof ConnectException || e.getCause() instanceof UnknownHostException;
            return PgPaymentResult.withoutPayment(neverSent ? Status.NOT_APPROVED : Status.UNKNOWN, e.toString());
        }
    }

    /** 결제가 지금 어떤 상태이고 얼마가 남아 있는지 조회한다. */
    public PgPaymentResult find(String paymentKey) {
        try {
            return send(webClient.get().uri("/v1/payments/{paymentKey}", paymentKey), TossPayment::toResult,
                    (status, error) -> PgPaymentResult.withoutPayment(
                            "NOT_FOUND_PAYMENT".equals(error.code()) ? Status.NOT_APPROVED : Status.UNKNOWN, reason(error)));
        } catch (RuntimeException e) {
            return PgPaymentResult.withoutPayment(Status.UNKNOWN, e.toString());
        }
    }

    /** 결제 금액의 전부나 일부를 취소한다. 응답을 받지 못했으면 같은 멱등키로 다시 요청해야 두 번 취소되지 않는다. */
    public PgCancelResult cancel(String paymentKey, Long amount, String reason, String idempotencyKey) {
        WebClient.RequestHeadersSpec<?> request = webClient.post()
                .uri("/v1/payments/{paymentKey}/cancel", paymentKey)
                .header(IDEMPOTENCY_KEY, idempotencyKey)
                .bodyValue(Map.of("cancelReason", reason, "cancelAmount", amount));
        try {
            return send(request, payment -> new PgCancelResult(PgCancelResult.Status.CANCELED, payment.status()),
                    (status, error) -> new PgCancelResult(STILL_PROCESSING.equals(error.code())
                            ? PgCancelResult.Status.UNKNOWN : PgCancelResult.Status.FAILED, reason(error)));
        } catch (RuntimeException e) {
            return new PgCancelResult(PgCancelResult.Status.UNKNOWN, e.toString());
        }
    }

    private <T> T send(WebClient.RequestHeadersSpec<?> request, Function<TossPayment, T> onPayment,
                       BiFunction<HttpStatusCode, TossErrorResponseDto, T> onError) {
        return request.exchangeToMono(response -> response.statusCode().is2xxSuccessful()
                        ? response.bodyToMono(TossPayment.class).map(onPayment)
                        : response.bodyToMono(TossErrorResponseDto.class).map(error -> onError.apply(response.statusCode(), error)))
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("응답 본문이 없음")))
                .block();
    }

    private static String reason(TossErrorResponseDto error) {
        return error.code() + ": " + error.message();
    }

    private record TossPayment(String status, String orderId, Long totalAmount, Long balanceAmount) {

        PgPaymentResult toResult() {
            return new PgPaymentResult(switch (status) {
                case "DONE" -> Status.APPROVED;
                case "ABORTED", "EXPIRED", "CANCELED" -> Status.NOT_APPROVED;
                case "READY", "IN_PROGRESS" -> Status.NOT_YET;
                default -> Status.UNKNOWN; // 입금 대기, 부분 취소. 카드 결제 승인에서는 나오지 않는다
            }, orderId, totalAmount, balanceAmount, status);
        }
    }
}

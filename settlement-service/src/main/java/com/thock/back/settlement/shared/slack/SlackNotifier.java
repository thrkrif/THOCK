package com.thock.back.settlement.shared.slack;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Component
@Slf4j
public class SlackNotifier {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final RestClient restClient;
    private final String webhookUrl;

    public SlackNotifier(@Value("${slack.webhook-url:}") String webhookUrl) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build());
        requestFactory.setReadTimeout(TIMEOUT);
        // 본문을 모아서 보내야 Content-Length가 붙는다. 그냥 보내면 chunked로 나간다
        this.restClient = RestClient.builder()
                .requestFactory(new BufferingClientHttpRequestFactory(requestFactory))
                .build();
        this.webhookUrl = webhookUrl;
    }

    public void notifyMonthlySettlementFailure(Long sellerId, String targetYearMonth, int retryCount, String reason) {
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("[Slack] webhook-url is empty. skip monthly settlement failure alert.");
            return;
        }

        String text = """
                :rotating_light: 월별 정산 최종 실패(재시도 한도 초과)
                - service: settlement-service
                - sellerId: %s
                - targetYearMonth: %s
                - retryCount: %s
                - reason: %s
                """.formatted(sellerId, targetYearMonth, retryCount, sanitize(reason));

        try {
            restClient.post()
                    .uri(webhookUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("text", text))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.error("[Slack] monthly settlement failure alert send failed. sellerId={}, targetYearMonth={}",
                    sellerId, targetYearMonth, e);
        }
    }

    private String sanitize(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unknown";
        }
        String singleLine = reason.replace('\n', ' ').replace('\r', ' ');
        return singleLine.length() > 300 ? singleLine.substring(0, 300) + "..." : singleLine;
    }
}

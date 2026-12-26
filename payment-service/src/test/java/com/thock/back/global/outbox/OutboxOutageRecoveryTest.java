package com.thock.back.global.outbox;

import com.thock.back.global.outbox.entity.OutboxEvent;
import com.thock.back.global.outbox.entity.OutboxStatus;
import com.thock.back.global.outbox.repository.OutboxEventRepository;
import com.thock.back.global.security.JwtValidator;
import com.thock.back.payment.PaymentServiceApplication;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

/**
 * 공통 아웃박스의 재발행 문제를 재현한다. 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@SpringBootTest(classes = PaymentServiceApplication.class, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration,org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration",
        "spring.kafka.listener.auto-startup=false",
        "spring.datasource.url=jdbc:h2:mem:outbox_outage;DB_CLOSE_DELAY=-1",
        "outbox.enabled=true",
        // 스케줄러가 끼어들지 않게 하고 테스트에서 직접 호출한다
        "outbox.poller.interval-ms=86400000",
        "outbox.poller.retry-interval-ms=86400000",
        "outbox.poller.recover-interval-ms=86400000"
})
class OutboxOutageRecoveryTest {

    private static final int MAX_RETRY = 5;

    @Autowired
    private OutboxPoller outboxPoller;
    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @MockitoBean(name = "outboxKafkaTemplate")
    private KafkaTemplate<String, String> outboxKafkaTemplate;
    @MockitoBean
    private JwtValidator jwtValidator;

    @Test
    @Disabled("주문 Saga 2단계(이벤트 유실 방지)에서 고치면서 켠다")
    @DisplayName("[12] Kafka 장애로 발행에 계속 실패한 이벤트도 복구된 뒤에는 발행된다")
    void failedEvent_isPublishedAfterKafkaRecovers() {
        Long eventId = outboxEventRepository.save(
                OutboxEvent.create("Order", "1", "SomeEvent", "some.topic", "{}")).getId();
        given(outboxKafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka 장애")));
        for (int i = 0; i < MAX_RETRY; i++) {
            outboxPoller.pollAndPublish();
        }

        given(outboxKafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.completedFuture(null));
        outboxPoller.retryFailedEvents();
        outboxPoller.pollAndPublish();

        assertThat(outboxEventRepository.findById(eventId).orElseThrow().getStatus())
                .isEqualTo(OutboxStatus.SENT);
    }
}

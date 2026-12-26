package com.thock.back.product.in;

import com.thock.back.global.kafka.KafkaConfig;
import com.thock.back.global.kafka.KafkaTopics;
import com.thock.back.shared.payment.dto.PaymentDto;
import com.thock.back.shared.payment.event.PaymentCompletedEvent;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * market과 payment가 함께 쓰는 공통 Kafka 리스너 설정의 실패 처리를 확인한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@SpringJUnitConfig({KafkaConfig.class, CommonKafkaListenerFailureTest.FailingListener.class})
@EmbeddedKafka(
        partitions = 1,
        topics = {KafkaTopics.PAYMENT_COMPLETED, CommonKafkaListenerFailureTest.DLQ},
        bootstrapServersProperty = "spring.kafka.bootstrap-servers"
)
@DirtiesContext
class CommonKafkaListenerFailureTest {

    static final String DLQ = KafkaTopics.PAYMENT_COMPLETED + ".dlq";

    @Autowired
    @Qualifier("kafkaTemplate")
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Autowired
    private KafkaListenerEndpointRegistry registry;
    @Autowired
    private EmbeddedKafkaBroker broker;

    @Test
    @Disabled("주문 Saga 2단계(이벤트 유실 방지)에서 고치면서 켠다")
    @DisplayName("[13] 처리에 계속 실패한 이벤트는 버리지 않고 DLQ에 남긴다")
    void eventThatKeepsFailing_isSentToDlq() throws Exception {
        registry.getListenerContainers().forEach(container ->
                ContainerTestUtils.waitForAssignment(container, broker.getPartitionsPerTopic()));

        kafkaTemplate.send(KafkaTopics.PAYMENT_COMPLETED, new PaymentCompletedEvent(
                new PaymentDto(1L, "ORDER-1", "payment-key", 1L, 10_000L, 10_000L, LocalDateTime.now(), 0L))).get();

        Map<String, Object> properties = KafkaTestUtils.consumerProps("dlq-check", "true", broker);
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                properties, new StringDeserializer(), new StringDeserializer()).createConsumer()) {
            broker.consumeFromAnEmbeddedTopic(consumer, DLQ);
            // 지금 설정은 약 4초 동안 10번 시도하고 이벤트를 버린다
            assertThat(KafkaTestUtils.getRecords(consumer, Duration.ofSeconds(10)))
                    .anySatisfy(record -> assertThat(record.value()).contains("ORDER-1"));
        }
    }

    @Configuration
    static class FailingListener {

        @KafkaListener(topics = KafkaTopics.PAYMENT_COMPLETED, groupId = "failing-listener")
        void handle(PaymentCompletedEvent event) {
            throw new IllegalStateException("DB 일시 장애");
        }
    }
}

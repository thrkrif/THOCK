package com.thock.back.payment.app;

import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.kafka.KafkaEventPublisher;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.global.security.JwtValidator;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentMember;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.Wallet;
import com.thock.back.payment.in.PaymentKafkaListener;
import com.thock.back.payment.out.PaymentLogRepository;
import com.thock.back.payment.out.PaymentMemberRepository;
import com.thock.back.payment.out.PaymentRepository;
import com.thock.back.payment.out.WalletRepository;
import com.thock.back.payment.support.FakeToss;
import com.thock.back.shared.market.event.MarketOrderBeforePaymentCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import com.thock.back.shared.payment.dto.BeforePaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import com.thock.back.shared.payment.event.PaymentCompletedEvent;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 결제 정합성 문제를 재현한다. 고친 뒤의 기대 동작으로 작성했고, 고치면서 하나씩 켠다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration,org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration",
        "spring.kafka.listener.auto-startup=false",
        "spring.datasource.url=jdbc:h2:mem:payment_consistency;DB_CLOSE_DELAY=-1",
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=1000"
})
@AutoConfigureMockMvc(addFilters = false)
class PaymentConsistencyTest {

    private static final String APPROVAL = "주문 Saga 1단계(결제 승인)에서 고치면서 켠다";
    private static final String REFUND = "주문 Saga 1단계(환불)에서 고치면서 켠다";

    private static final FakeToss TOSS = new FakeToss();
    private static final AtomicLong MEMBER_ID = new AtomicLong();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PaymentKafkaListener listener;
    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentMemberRepository paymentMemberRepository;
    @Autowired
    private WalletRepository walletRepository;
    @Autowired
    private PaymentLogRepository paymentLogRepository;
    @Autowired
    private DataSource dataSource;

    // 서비스 안의 이벤트는 실제로 처리하고 Kafka 발행만 막는다
    @MockitoSpyBean
    private EventPublisher eventPublisher;
    @MockitoBean
    private KafkaEventPublisher kafkaEventPublisher;
    @MockitoBean
    private JwtValidator jwtValidator;

    private Long memberId;

    @BeforeAll
    static void startToss() throws IOException {
        TOSS.start();
    }

    @AfterAll
    static void stopToss() throws IOException {
        TOSS.shutdown();
    }

    @DynamicPropertySource
    static void tossProperties(DynamicPropertyRegistry registry) {
        registry.add("custom.payment.toss.baseUrl", TOSS::baseUrl);
        registry.add("custom.payment.toss.payments.secretKey", () -> "test-key");
    }

    @BeforeEach
    void setUp() {
        TOSS.reset();
        memberId = MEMBER_ID.incrementAndGet();
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[3] PG가 승인한 뒤 내부 처리가 실패하면, 취소로 끝내지 않고 확인 대상으로 남긴다")
    void approvedByPg_thenInternalFailure_staysPending() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        doThrow(new IllegalStateException("이벤트 저장 실패"))
                .when(eventPublisher).publish(isA(PaymentCompletedEvent.class));

        confirm(orderId, 10_000L);
        cancelBeforePayment(orderId);

        assertThat(TOSS.approvedAmounts()).containsExactly(10_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PG_PENDING);
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[4] 완료된 결제는 결제 전 취소가 늦게 도착해도 완료 상태를 유지한다")
    void completedPayment_isNotOverwrittenByLateCancel() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);

        cancelBeforePayment(orderId);

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
    }

    @Test
    @Disabled(REFUND)
    @DisplayName("[6] PG로 낸 돈은 PG로만 돌려주고 예치금은 늘리지 않는다")
    void refundOfPgPayment_doesNotIncreaseWallet() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);

        refund(orderId, 10_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
        assertThat(walletBalance()).isZero();
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[7] 예치금과 PG를 함께 쓰면 예치금 몫이 차감된다")
    void mixedPayment_withdrawsWalletShare() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);

        confirm(orderId, 7_000L);

        assertThat(TOSS.approvedAmounts()).containsExactly(7_000L);
        assertThat(walletBalance()).isZero();
    }

    @Test
    @Disabled(REFUND)
    @DisplayName("[7] 예치금과 PG로 나눠 낸 주문을 전액 환불하면 낸 만큼씩 돌려준다")
    void refundOfMixedPayment_returnsEachShare() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);
        confirm(orderId, 7_000L);

        refund(orderId, 10_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(7_000L);
        assertThat(walletBalance()).isEqualTo(3_000L);
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[9] 주문 금액과 다른 금액으로 승인을 요청하면 PG를 호출하지 않는다")
    void confirmWithDifferentAmount_doesNotCallPg() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);

        MockHttpServletResponse response = confirm(orderId, 100L);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(TOSS.approvedAmounts()).isEmpty();
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[10] PG 승인을 기다리는 동안 DB 커넥션을 쥐지 않는다")
    void waitingForApproval_holdsNoConnection() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        List<Integer> activeConnections = recordActiveConnectionsDuringPgCall();

        MockHttpServletResponse response = confirm(orderId, 10_000L);

        assertThat(activeConnections).containsExactly(0);
        // @Transactional과 OSIV만 끄면 승인된 뒤 409로 실패한다. 결제까지 끝나는지 함께 확인한다
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
    }

    @Test
    @Disabled(REFUND)
    @DisplayName("[10] PG 취소를 기다리는 동안 DB 커넥션을 쥐지 않는다")
    void waitingForCancel_holdsNoConnection() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);
        List<Integer> activeConnections = recordActiveConnectionsDuringPgCall();

        refund(orderId, 10_000L);

        assertThat(activeConnections).containsExactly(0);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[11] 이미 완료된 결제를 다시 승인 요청하면 성공으로 응답하고 PG를 다시 호출하지 않는다")
    void confirmCompletedPaymentAgain_returnsSuccess() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);

        MockHttpServletResponse response = confirm(orderId, 10_000L);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(TOSS.approvedAmounts()).hasSize(1);
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[11] 취소된 결제의 승인 요청은 완료된 결제와 구분되는 오류로 응답한다")
    void confirmCanceledPayment_isDistinguishedFromCompleted() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        cancelBeforePayment(orderId);

        MockHttpServletResponse response = confirm(orderId, 10_000L);

        assertThat(response.getStatus()).isBetween(400, 499);
        // 프론트는 이 코드를 "이미 결제 완료"로 보고 성공 화면을 띄운다
        assertThat(response.getContentAsString()).doesNotContain(ErrorCode.PAYMENT_NOT_REQUEST.getCode());
    }

    @Test
    @Disabled(APPROVAL)
    @DisplayName("[15] 커넥션 풀 크기만큼 동시에 승인해도 서로 기다리다 멈추지 않고 결제 로그가 모두 저장된다")
    void concurrentApprovalsUpToPoolSize_doNotBlockEachOther() {
        String first = givenPayment(10_000L, 10_000L, 0L);
        memberId = MEMBER_ID.incrementAndGet();
        String second = givenPayment(10_000L, 10_000L, 0L);
        long logsBefore = paymentLogRepository.count();
        // 두 승인이 모두 PG를 기다리는 상태에서 함께 다음 단계로 넘어가게 한다
        CyclicBarrier bothWaiting = new CyclicBarrier(2);
        TOSS.onRequest(() -> awaitAll(bothWaiting));

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> confirmUnchecked(first)),
                CompletableFuture.runAsync(() -> confirmUnchecked(second))).join();

        assertThat(statusOf(first)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(statusOf(second)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(paymentLogRepository.count() - logsBefore).isEqualTo(2);
    }

    private String givenPayment(Long amount, Long pgAmount, Long walletBalance) {
        LocalDateTime now = LocalDateTime.now();
        PaymentMember member = paymentMemberRepository.save(new PaymentMember(
                "buyer" + memberId + "@test.com", "buyer", MemberState.ACTIVE, MemberRole.USER,
                memberId, now, now, null, null, null));
        Wallet wallet = new Wallet(member);
        if (walletBalance > 0) {
            wallet.depositBalance(walletBalance);
        }
        walletRepository.save(wallet);

        String orderId = "ORDER-" + memberId;
        paymentRepository.save(new Payment(pgAmount, member, PaymentStatus.REQUESTED, orderId, amount, ""));
        return orderId;
    }

    private MockHttpServletResponse confirm(String orderId, Long amount) throws Exception {
        return mockMvc.perform(post("/api/v1/payments/confirm/toss")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paymentKey": "payment-key", "orderId": "%s", "amount": %d}
                                """.formatted(orderId, amount)))
                .andReturn().getResponse();
    }

    private void confirmUnchecked(String orderId) {
        try {
            confirm(orderId, 10_000L);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitAll(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void cancelBeforePayment(String orderId) {
        listener.handle(new MarketOrderBeforePaymentCanceledEvent(new BeforePaymentCancelRequestDto(orderId)));
    }

    private void refund(String orderId, Long amount) {
        listener.handle(new MarketOrderPaymentRequestCanceledEvent(
                new PaymentCancelRequestDto(orderId, "단순 변심", amount)));
    }

    private List<Integer> recordActiveConnectionsDuringPgCall() throws Exception {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        List<Integer> recorded = new CopyOnWriteArrayList<>();
        TOSS.onRequest(() -> recorded.add(hikari.getHikariPoolMXBean().getActiveConnections()));
        return recorded;
    }

    private PaymentStatus statusOf(String orderId) {
        return paymentRepository.findByOrderId(orderId).orElseThrow().getStatus();
    }

    private Long walletBalance() {
        return walletRepository.findByHolderId(memberId).orElseThrow().getBalance();
    }
}

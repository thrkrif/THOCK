package com.thock.back.payment.support;

import com.jayway.jsonpath.JsonPath;
import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.kafka.KafkaEventPublisher;
import com.thock.back.global.security.JwtValidator;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentMember;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.Wallet;
import com.thock.back.payment.in.PaymentKafkaListener;
import com.thock.back.payment.out.PaymentMemberRepository;
import com.thock.back.payment.out.PaymentRepository;
import com.thock.back.payment.out.WalletRepository;
import com.thock.back.shared.member.domain.MemberRole;
import com.thock.back.shared.member.domain.MemberState;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.io.UnsupportedEncodingException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 서비스 전체를 가짜 토스에 붙여 결제 흐름을 확인하는 테스트의 공통 부분. 스케줄러는 테스트에서 직접 실행한다. */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration,org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration",
        "spring.kafka.listener.auto-startup=false",
        "spring.datasource.url=jdbc:h2:mem:payment_integration;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=1000",
        "inbox.enabled=true",
        "payment.confirm.check-interval-ms=3600000",
        "payment.refund.interval-ms=3600000"
})
@AutoConfigureMockMvc(addFilters = false)
public abstract class PaymentIntegrationTest {

    // 테스트 클래스들이 스프링 컨텍스트와 함께 나눠 쓰므로 끄지 않는다
    protected static final FakeToss TOSS = new FakeToss();
    private static final AtomicLong MEMBER_ID = new AtomicLong();

    @Autowired
    protected MockMvc mockMvc;
    @Autowired
    protected PaymentKafkaListener listener;
    @Autowired
    protected PaymentRepository paymentRepository;
    @Autowired
    protected PaymentMemberRepository paymentMemberRepository;
    @Autowired
    protected WalletRepository walletRepository;
    @Autowired
    protected JdbcTemplate jdbcTemplate;
    @Autowired
    private DataSource dataSource;

    // 서비스 안의 이벤트는 실제로 처리하고 Kafka 발행만 막는다
    @MockitoSpyBean
    protected EventPublisher eventPublisher;
    @MockitoBean
    private KafkaEventPublisher kafkaEventPublisher;
    @MockitoBean
    private JwtValidator jwtValidator;

    protected Long memberId;

    @DynamicPropertySource
    static void tossProperties(DynamicPropertyRegistry registry) {
        registry.add("custom.payment.toss.baseUrl", TOSS::baseUrl);
        registry.add("custom.payment.toss.payments.secretKey", () -> "test-key");
    }

    @BeforeEach
    void resetToss() {
        TOSS.reset();
        useNewMember();
    }

    protected void useNewMember() {
        memberId = MEMBER_ID.incrementAndGet();
    }

    protected String givenPayment(Long amount, Long pgAmount, Long walletBalance) {
        LocalDateTime now = LocalDateTime.now();
        PaymentMember member = paymentMemberRepository.save(new PaymentMember(
                "buyer" + memberId + "@test.com", "buyer", MemberState.ACTIVE, MemberRole.USER,
                memberId, now, now, null, null, null));
        Wallet wallet = new Wallet(member);
        if (walletBalance > 0) {
            wallet.depositBalance(walletBalance);
        }
        walletRepository.save(wallet);

        String orderId = "ORDER-20261228-%012X".formatted(memberId);
        paymentRepository.save(new Payment(pgAmount, member, PaymentStatus.REQUESTED, orderId, amount, ""));
        return orderId;
    }

    // 결제 키는 결제창을 열 때마다 새로 발급되므로 주문마다 다르다
    protected String paymentKeyOf(String orderId) {
        return "key-" + orderId;
    }

    protected MockHttpServletResponse confirm(String orderId, Long amount) throws Exception {
        return confirm(paymentKeyOf(orderId), orderId, amount);
    }

    protected MockHttpServletResponse confirm(String paymentKey, String pgOrderNumber, Long amount) throws Exception {
        return mockMvc.perform(post("/api/v1/payments/confirm/toss")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paymentKey": "%s", "orderId": "%s", "amount": %d}
                                """.formatted(paymentKey, pgOrderNumber, amount)))
                .andReturn().getResponse();
    }

    protected String errorCode(MockHttpServletResponse response) {
        try {
            return JsonPath.read(response.getContentAsString(), "$.code");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected List<Integer> recordActiveConnectionsDuringPgCall() throws Exception {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        List<Integer> recorded = new CopyOnWriteArrayList<>();
        TOSS.onRequest(() -> recorded.add(hikari.getHikariPoolMXBean().getActiveConnections()));
        return recorded;
    }

    protected Payment paymentOf(String orderId) {
        return paymentRepository.findByOrderId(orderId).orElseThrow();
    }

    protected PaymentStatus statusOf(String orderId) {
        return paymentOf(orderId).getStatus();
    }

    protected Long walletBalance() {
        return walletRepository.findByHolderId(memberId).orElseThrow().getBalance();
    }
}

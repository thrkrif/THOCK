package com.thock.back.payment.app;

import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.app.scheduler.PaymentRefundScheduler;
import com.thock.back.payment.domain.PaymentRefund;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.RefundStatus;
import com.thock.back.payment.out.PaymentRefundRepository;
import com.thock.back.payment.support.FakeToss.RecordedCancel;
import com.thock.back.payment.support.PaymentIntegrationTest;
import com.thock.back.shared.market.dto.OrderDto;
import com.thock.back.shared.market.event.MarketOrderBeforePaymentCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentCompletedEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentRequestCanceledEvent;
import com.thock.back.shared.member.domain.MemberState;
import com.thock.back.shared.payment.dto.BeforePaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.RefundResponseDto;
import com.thock.back.shared.payment.event.PaymentRefundCompletedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * 결제한 수단으로 한 번만 환불하는지, PG 취소가 실패하거나 결과를 몰라도 끝까지 처리하는지 확인한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
class PaymentRefundTest extends PaymentIntegrationTest {

    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentRefundTransaction paymentRefundTransaction;
    @Autowired
    private PaymentRefundScheduler scheduler;

    @Test
    @DisplayName("[6] PG로 낸 돈은 PG로만 돌려주고 예치금은 늘리지 않는다")
    void refundOfPgPayment_doesNotIncreaseWallet() throws Exception {
        String orderId = givenPaid(10_000L, 0L);

        refund(orderId, 10_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
        assertThat(walletBalance()).isZero();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        verifyCompleted(orderId, 10_000L, 1);
        // 예치금 내역에는 남지 않으므로 결제 내역에서 환불을 볼 수 있어야 한다
        assertThat(jdbcTemplate.queryForList(
                "select payment_status, refunded_amount from payment_payment_logs where order_id = ? order by id desc limit 1", orderId))
                .singleElement().satisfies(log -> assertThat(log.values()).containsExactly("CANCELED", 10_000L));
    }

    @Test
    @DisplayName("[7] 예치금과 PG로 나눠 낸 주문을 전액 환불하면 낸 만큼씩 돌려준다")
    void refundOfMixedPayment_returnsEachShare() throws Exception {
        String orderId = givenPaid(7_000L, 3_000L);

        refund(orderId, 10_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(7_000L);
        assertThat(walletBalance()).isEqualTo(3_000L);
        assertThat(walletLogs()).containsExactly("주문_출금 3000", "전체취소_입금 3000");
    }

    @Test
    @DisplayName("나눠서 환불하면 PG로 낸 돈부터 돌려주고, 모두 돌려주면 취소된 결제가 된다")
    void partialRefunds_useUpPgShareFirst() throws Exception {
        String orderId = givenPaid(7_000L, 3_000L);

        refund(orderId, 5_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(5_000L);
        assertThat(walletBalance()).isZero();
        assertThat(paymentOf(orderId).getRefundedAmount()).isEqualTo(5_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);

        refund(orderId, 5_000L);

        assertThat(TOSS.canceledAmounts()).containsExactly(5_000L, 2_000L);
        assertThat(walletBalance()).isEqualTo(3_000L);
        assertThat(walletLogs()).endsWith("부분취소_입금 3000");
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        verifyCompleted(orderId, 5_000L, 2);
    }

    @Test
    @DisplayName("예치금으로만 낸 주문은 PG를 호출하지 않고 예치금으로 돌려준다")
    void refundOfWalletPayment_doesNotCallPg() {
        String orderId = givenPaidByWallet(10_000L);

        refund(orderId, 4_000L);

        assertThat(walletBalance()).isEqualTo(4_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
        assertThat(TOSS.cancelRequests()).isEmpty();
    }

    @Test
    @DisplayName("전액 할인받아 낸 돈이 없는 주문도 환불을 완료해 주문의 취소가 끝나게 한다")
    void refundOfFreeOrder_completes() {
        String orderId = givenPaidByWallet(0L);

        refund(orderId, 0L);

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(walletLogs()).doesNotContain("전체취소_입금 0");
        verifyCompleted(orderId, 0L, 1);
    }

    @Test
    @DisplayName("[8] 금액과 사유가 같아도 요청 ID가 다르면 모두 환불하고, 같은 요청이 다시 오면 무시한다")
    void sameAmountRequests_areDistinguishedById() throws Exception {
        String orderId = givenPaid(15_000L, 15_000L);

        request(orderId, 10_000L, "first");
        request(orderId, 10_000L, "second");
        request(orderId, 10_000L, "first");
        processAll(orderId);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L, 5_000L);
        assertThat(walletBalance()).isEqualTo(5_000L);
        assertThat(paymentOf(orderId).getRefundedAmount()).isEqualTo(20_000L);
        assertThat(refundsOf(orderId)).extracting(PaymentRefund::getRefundId).containsExactly("first", "second");
    }

    @Test
    @DisplayName("요청 ID가 생기기 전에 발행된 이벤트도 한 번만 환불한다")
    void requestWithoutId_isRefundedOnce() throws Exception {
        String orderId = givenPaid(30_000L, 0L);

        request(orderId, 10_000L, null);
        request(orderId, 10_000L, null);
        processAll(orderId);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
    }

    @Test
    @DisplayName("[10] 환불 요청을 받을 때는 PG를 호출하지 않고, PG 취소를 기다리는 동안에는 DB 커넥션을 쥐지 않는다")
    void waitingForCancel_holdsNoConnection() throws Exception {
        String orderId = givenPaid(10_000L, 0L);
        List<Integer> activeConnections = recordActiveConnectionsDuringPgCall();

        request(orderId, 10_000L, UUID.randomUUID().toString());
        assertThat(activeConnections).isEmpty();

        scheduler.processRefunds();
        assertThat(activeConnections).containsExactly(0, 0); // 조회와 취소
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    @DisplayName("[10] 취소됐는데 응답을 받지 못하면, 다시 취소하지 않고 PG에 남은 금액을 보고 완료한다")
    void lostResponse_isResolvedByRemainingBalance() throws Exception {
        String orderId = givenPaid(30_000L, 0L);
        TOSS.loseNextResponse();

        refund(orderId, 10_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);

        retryNow(orderId);

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
        assertThat(TOSS.cancelRequests()).hasSize(1);
        verifyCompleted(orderId, 10_000L, 1);
    }

    @Test
    @DisplayName("[10] 응답이 없었고 PG에 남은 금액도 그대로면, 앞선 요청이 처리 중일 수 있으므로 같은 멱등키로 다시 요청한다")
    void lostRequest_isRetriedWithSameKey() throws Exception {
        String orderId = givenPaid(30_000L, 0L);
        TOSS.loseNextRequest();

        refund(orderId, 10_000L);
        retryNow(orderId);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
        assertThat(TOSS.cancelRequests()).extracting(RecordedCancel::idempotencyKey).hasSize(2).containsOnly(refundIdOf(orderId));
    }

    @Test
    @DisplayName("PG가 오류로 답하면 멱등키를 바꿔 다시 요청한다. 같은 키로는 같은 오류만 받는다")
    void failedCancel_isRetriedWithNewKey() throws Exception {
        String orderId = givenPaid(30_000L, 0L);
        TOSS.failNext(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");

        refund(orderId, 10_000L);
        assertThat(TOSS.canceledAmounts()).isEmpty();
        retryNow(orderId);

        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
        assertThat(TOSS.cancelRequests()).extracting(RecordedCancel::idempotencyKey).doesNotHaveDuplicates().hasSize(2);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
    }

    @Test
    @DisplayName("PG에 남은 금액을 확인하지 못하면 취소하지 않고 미룬다")
    void unknownBalance_postponesCancel() throws Exception {
        String orderId = givenPaid(10_000L, 0L);
        TOSS.failNextFind(500, "FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING");

        refund(orderId, 10_000L);
        assertThat(TOSS.cancelRequests()).isEmpty();

        retryNow(orderId);
        assertThat(TOSS.canceledAmounts()).containsExactly(10_000L);
    }

    @Test
    @DisplayName("PG에 남은 금액이 예상과 다르면 취소하지 않고, 사람이 남은 만큼 취소하면 완료한다")
    void unexpectedBalance_isLeftForHuman() throws Exception {
        String orderId = givenPaid(10_000L, 0L);
        TOSS.cancelOutside(paymentKeyOf(orderId), 4_000L);

        refund(orderId, 10_000L);
        assertThat(TOSS.cancelRequests()).isEmpty();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);

        TOSS.cancelOutside(paymentKeyOf(orderId), 6_000L);
        retryNow(orderId);
        assertThat(TOSS.cancelRequests()).isEmpty();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    @DisplayName("PG를 취소한 뒤 저장에 실패하면 예치금도 그대로 두고, 다시 시도할 때 저장만 이어서 한다")
    void failureAfterCancel_isResumedWithoutCancelingAgain() throws Exception {
        String orderId = givenPaid(7_000L, 3_000L);
        doThrow(new IllegalStateException("이벤트 저장 실패")).doCallRealMethod()
                .when(eventPublisher).publish(isA(PaymentRefundCompletedEvent.class));

        refund(orderId, 10_000L);
        assertThat(walletBalance()).isZero();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);

        retryNow(orderId);
        assertThat(walletBalance()).isEqualTo(3_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.cancelRequests()).hasSize(1);
    }

    @Test
    @DisplayName("정지된 회원에게 돌려주지 못한 예치금은 남겨 두고, 정지가 풀리면 이어서 돌려준다")
    void walletOfInactiveMember_isRefundedLater() throws Exception {
        String orderId = givenPaid(7_000L, 3_000L);

        setMemberState(MemberState.INACTIVE);
        refund(orderId, 10_000L);
        assertThat(walletBalance()).isZero();
        verifyCompleted(orderId, 10_000L, 0);

        setMemberState(MemberState.ACTIVE);
        retryNow(orderId);
        assertThat(walletBalance()).isEqualTo(3_000L);
        assertThat(TOSS.cancelRequests()).hasSize(1);
        verifyCompleted(orderId, 10_000L, 1);
    }

    @Test
    @DisplayName("앞선 환불이 끝나기 전에는 같은 결제의 다음 환불을 시작하지 않지만, 다른 결제의 환불은 막지 않는다")
    void laterRefundOfSamePayment_waits() throws Exception {
        String blocked = givenPaid(30_000L, 0L);
        useNewMember();
        String other = givenPaid(5_000L, 0L);
        TOSS.loseNextRequest();

        refund(blocked, 10_000L);
        refund(blocked, 20_000L);
        refund(other, 5_000L);
        assertThat(TOSS.canceledAmounts()).containsExactly(5_000L);

        retryNow(blocked);
        scheduler.processRefunds();
        assertThat(TOSS.canceledAmounts()).containsExactly(5_000L, 10_000L, 20_000L);
        assertThat(statusOf(blocked)).isEqualTo(PaymentStatus.CANCELED);
    }

    @Test
    @DisplayName("여러 서버가 같은 환불을 처리해도 한 곳만 시작하고 한 번만 반영한다")
    void sameRefundOnTwoServers_isAppliedOnce() throws Exception {
        String orderId = givenPaid(7_000L, 3_000L);
        request(orderId, 10_000L, UUID.randomUUID().toString());
        Long id = refundsOf(orderId).get(0).getId();

        assertThat(paymentRefundTransaction.start(id)).isPresent();
        assertThat(paymentRefundTransaction.start(id)).isEmpty();
        paymentRefundTransaction.complete(id);
        paymentRefundTransaction.complete(id);

        assertThat(walletBalance()).isEqualTo(3_000L);
        verifyCompleted(orderId, 10_000L, 1);
    }

    @Test
    @DisplayName("끝나지 않은 환불은 1분, 2분, 4분으로 간격을 늘려 최대 1시간마다 다시 시도한다")
    void retryInterval_growsUpToOneHour() throws Exception {
        String orderId = givenPaid(10_000L, 0L);
        TOSS.cancelOutside(paymentKeyOf(orderId), 1L);
        refund(orderId, 10_000L);

        for (int minutes : new int[]{1, 2, 4, 8, 16, 32, 60, 60}) {
            assertThat(refundsOf(orderId)).singleElement().satisfies(refund -> assertThat(refund.getNextAttemptAt())
                    .isCloseTo(LocalDateTime.now().plusMinutes(minutes), within(10, ChronoUnit.SECONDS)));
            scheduler.processRefunds(); // 아직 시각이 되지 않았으므로 아무것도 하지 않는다
            retryNow(orderId);
        }
        assertThat(refundsOf(orderId)).singleElement().satisfies(refund -> assertThat(refund.getAttempts()).isEqualTo(9));
    }

    @Test
    @DisplayName("취소 사유가 토스 제한보다 길면 잘라서 보낸다")
    void longReason_isTruncated() throws Exception {
        String orderId = givenPaid(10_000L, 0L);

        listener.handle(new MarketOrderPaymentRequestCanceledEvent(
                new PaymentCancelRequestDto(orderId, "가".repeat(280), 10_000L, UUID.randomUUID().toString())));
        scheduler.processRefunds();

        assertThat(TOSS.cancelRequests()).singleElement()
                .satisfies(cancel -> assertThat(cancel.reason()).isEqualTo("가".repeat(200)));
    }

    @Test
    @DisplayName("환불할 수 없는 요청은 저장하지 않고 오류로 끝낸다")
    void invalidRequest_isRejected() throws Exception {
        String unpaid = givenPayment(10_000L, 10_000L, 0L);
        assertRejected(unpaid, 10_000L, ErrorCode.PAYMENT_NOT_COMPLETE);
        listener.handle(new MarketOrderBeforePaymentCanceledEvent(new BeforePaymentCancelRequestDto(unpaid)));
        assertRejected(unpaid, 10_000L, ErrorCode.PAYMENT_NOT_COMPLETE);
        assertRejected("ORDER-NONE", 10_000L, ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER);

        useNewMember();
        String paid = givenPaid(10_000L, 0L);
        assertRejected(paid, -1L, ErrorCode.INVALID_REFUND_AMOUNT);
        assertRejected(paid, 10_001L, ErrorCode.INVALID_REFUND_AMOUNT);
        assertThatThrownBy(() -> listener.handle(new MarketOrderPaymentRequestCanceledEvent(
                new PaymentCancelRequestDto(paid, null, 10_000L, UUID.randomUUID().toString()))))
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REFUND_NOT_CANCEL_REASON);

        // 아직 끝나지 않은 환불도 돌려준 것으로 계산한다
        request(paid, 6_000L, UUID.randomUUID().toString());
        assertRejected(paid, 4_001L, ErrorCode.INVALID_REFUND_AMOUNT);
        request(paid, 4_000L, UUID.randomUUID().toString());
        processAll(paid);
        assertThat(statusOf(paid)).isEqualTo(PaymentStatus.CANCELED);
        assertRejected(paid, 1L, ErrorCode.PAYMENT_NOT_COMPLETE);
    }

    /** PG와 예치금으로 나눠 결제한 주문을 만든다. */
    private String givenPaid(Long pgAmount, Long walletAmount) throws Exception {
        String orderId = givenPayment(pgAmount + walletAmount, pgAmount, walletAmount);
        assertThat(confirm(orderId, pgAmount).getStatus()).isEqualTo(200);
        return orderId;
    }

    private String givenPaidByWallet(Long amount) {
        givenPayment(1L, 1L, amount); // 회원과 지갑을 만든다
        String orderId = "ORDER-WALLET-" + memberId;
        listener.handle(new MarketOrderPaymentCompletedEvent(new OrderDto(memberId, memberId, "buyer", orderId, amount)));
        return orderId;
    }

    private void request(String orderId, Long amount, String refundId) {
        listener.handle(new MarketOrderPaymentRequestCanceledEvent(
                new PaymentCancelRequestDto(orderId, "단순 변심", amount, refundId)));
    }

    /** 환불을 요청하고 한 번 처리한다. */
    private void refund(String orderId, Long amount) {
        request(orderId, amount, UUID.randomUUID().toString());
        scheduler.processRefunds();
    }

    /** 다음 시도 시각이 된 것처럼 만들고 다시 처리한다. */
    private void retryNow(String orderId) {
        jdbcTemplate.update("update payment_refunds set next_attempt_at = ? where payment_id = ? and status = 'REQUESTED'",
                LocalDateTime.now(), paymentOf(orderId).getId());
        scheduler.processRefunds();
    }

    private void processAll(String orderId) {
        for (int i = 0; i < refundsOf(orderId).size(); i++) {
            scheduler.processRefunds();
        }
        assertThat(refundsOf(orderId)).extracting(PaymentRefund::getStatus).containsOnly(RefundStatus.COMPLETED);
    }

    private void setMemberState(MemberState state) {
        jdbcTemplate.update("update payment_members set state = ? where id = ?", state.name(), memberId);
    }

    private List<PaymentRefund> refundsOf(String orderId) {
        Long paymentId = paymentOf(orderId).getId();
        return paymentRefundRepository.findAll().stream().filter(refund -> refund.getPayment().getId().equals(paymentId)).toList();
    }

    private String refundIdOf(String orderId) {
        return refundsOf(orderId).get(0).getRefundId();
    }

    private List<String> walletLogs() {
        return jdbcTemplate.queryForList(
                "select concat(event_type, ' ', amount) from payment_wallet_logs where holder_id = ? order by id", String.class, memberId);
    }

    private void verifyCompleted(String orderId, Long amount, int count) {
        List<PaymentRefundCompletedEvent> expected = refundsOf(orderId).stream()
                .filter(refund -> refund.getStatus() == RefundStatus.COMPLETED)
                .map(refund -> new PaymentRefundCompletedEvent(
                        new RefundResponseDto(memberId, orderId, amount, refund.getRefundId())))
                .toList();
        // 금액이 같아도 refundId가 달라 서로 다른 이벤트다
        assertThat(expected).hasSize(count).doesNotHaveDuplicates();
        expected.forEach(event -> verify(eventPublisher).publish(event));
    }

    private void assertRejected(String orderId, Long amount, ErrorCode expected) {
        long before = paymentRefundRepository.count();
        assertThatThrownBy(() -> request(orderId, amount, UUID.randomUUID().toString()))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("errorCode", expected);
        assertThat(paymentRefundRepository.count()).isEqualTo(before);
    }
}

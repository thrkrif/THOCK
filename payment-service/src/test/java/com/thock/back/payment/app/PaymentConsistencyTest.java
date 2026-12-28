package com.thock.back.payment.app;

import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.app.scheduler.PaymentConfirmScheduler;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.out.PaymentLogRepository;
import com.thock.back.payment.support.PaymentIntegrationTest;
import com.thock.back.shared.market.dto.OrderDto;
import com.thock.back.shared.market.event.MarketOrderBeforePaymentCanceledEvent;
import com.thock.back.shared.market.event.MarketOrderPaymentCompletedEvent;
import com.thock.back.shared.payment.dto.BeforePaymentCancelRequestDto;
import com.thock.back.shared.payment.event.PaymentCompletedEvent;
import com.thock.back.shared.payment.event.PaymentFailedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * 승인 중 어디서 실패하거나 겹쳐도 돈과 결제 상태가 맞는지 확인한다. 환불은 PaymentRefundTest에서 확인한다.
 * 대괄호 안의 번호는 docs/order-saga-plan.md의 "현재 문제" 번호다.
 */
class PaymentConsistencyTest extends PaymentIntegrationTest {

    @Autowired
    private PaymentLogRepository paymentLogRepository;
    @Autowired
    private PaymentConfirmScheduler scheduler;

    @Test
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
    @DisplayName("[3] 승인된 뒤 저장에 실패한 결제는 토스에 조회해 완료한다")
    void approvedByPg_thenInternalFailure_isCompletedByScheduler() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        doThrow(new IllegalStateException("이벤트 저장 실패")).doCallRealMethod()
                .when(eventPublisher).publish(isA(PaymentCompletedEvent.class));

        assertThat(errorCode(confirm(orderId, 10_000L))).isEqualTo(ErrorCode.PAYMENT_CONFIRM_PENDING.getCode());
        pendingFor(orderId, Duration.ofMinutes(2));
        scheduler.resolvePendingPayments();

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(TOSS.approvedAmounts()).hasSize(1);
    }

    @Test
    @DisplayName("[3] 승인 응답을 받지 못하면 확인 중으로 답하고, 1분이 지나면 토스에 조회해 완료한다")
    void lostResponse_isResolvedByLookup() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);
        TOSS.loseNextResponse();

        assertThat(errorCode(confirm(orderId, 7_000L))).isEqualTo(ErrorCode.PAYMENT_CONFIRM_PENDING.getCode());
        scheduler.resolvePendingPayments();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PG_PENDING);

        pendingFor(orderId, Duration.ofMinutes(2));
        scheduler.resolvePendingPayments();
        scheduler.resolvePendingPayments();

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(walletBalance()).isZero();
        assertThat(TOSS.approvedAmounts()).containsExactly(7_000L);
        verify(eventPublisher).publish(isA(PaymentCompletedEvent.class));
    }

    @Test
    @DisplayName("[3] 토스가 아직 승인하지 않은 결제는 기다리다가, 승인 가능 시간(10분)이 지나면 되돌린다")
    void neverApproved_isRevertedAfterConfirmLimit() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);
        TOSS.failNext(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
        confirm(orderId, 7_000L);
        TOSS.givenPayment(paymentKeyOf(orderId), orderId, 7_000L, "IN_PROGRESS");

        pendingFor(orderId, Duration.ofMinutes(9));
        scheduler.resolvePendingPayments();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.PG_PENDING);

        pendingFor(orderId, Duration.ofMinutes(11));
        scheduler.resolvePendingPayments();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.REQUESTED);
        assertThat(walletBalance()).isEqualTo(3_000L);
    }

    @Test
    @DisplayName("카드사가 거절하면 예치금 몫을 돌려주고, 결제창을 새로 열어 다시 결제할 수 있다")
    void rejectedPayment_canBePaidAgain() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);
        TOSS.failNext(403, "REJECT_CARD_PAYMENT");

        assertThat(errorCode(confirm(orderId, 7_000L))).isEqualTo(ErrorCode.TOSS_CONFIRM_FAIL.getCode());
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.REQUESTED);
        assertThat(walletBalance()).isEqualTo(3_000L);

        // 결제창을 새로 열면 결제 키가 바뀌고, 토스에 보내는 주문 번호에도 다른 구분값이 붙는다
        MockHttpServletResponse retried = confirm("new-key", orderId + "-k3j9", 7_000L);

        assertThat(retried.getStatus()).isEqualTo(200);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(walletBalance()).isZero();
        assertThat(TOSS.confirmedOrderNumbers()).containsExactly(orderId, orderId + "-k3j9");
    }

    @Test
    @DisplayName("이미 결제한 다른 주문의 결제 키로는 결제를 완료할 수 없다")
    void paymentKeyOfAnotherOrder_isNotAccepted() throws Exception {
        String paid = givenPayment(10_000L, 10_000L, 0L);
        confirm(paid, 10_000L);
        useNewMember();
        String unpaid = givenPayment(10_000L, 10_000L, 0L);

        // 토스는 같은 멱등키에 첫 응답(다른 주문의 승인)을 돌려준다
        assertThat(errorCode(confirm(paymentKeyOf(paid), unpaid, 10_000L))).isEqualTo(ErrorCode.TOSS_CONFIRM_FAIL.getCode());
        assertThat(statusOf(unpaid)).isEqualTo(PaymentStatus.REQUESTED);

        // 조회로 확정할 때도 마찬가지다
        TOSS.failNext(400, "ALREADY_PROCESSED_PAYMENT");
        confirm(paymentKeyOf(paid), unpaid, 10_000L);
        assertThat(statusOf(unpaid)).isEqualTo(PaymentStatus.PG_PENDING);
        pendingFor(unpaid, Duration.ofMinutes(2));
        scheduler.resolvePendingPayments();
        assertThat(statusOf(unpaid)).isEqualTo(PaymentStatus.REQUESTED);
    }

    @Test
    @DisplayName("같은 결제를 동시에 승인 요청해도 PG 승인과 예치금 출금은 한 번만 한다")
    void concurrentConfirmsOfSamePayment_approveOnce() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 6_000L);
        CyclicBarrier start = new CyclicBarrier(2);
        Supplier<String> request = () -> {
            awaitAll(start);
            MockHttpServletResponse response = confirmUnchecked(orderId, 7_000L);
            return response.getStatus() == 200 ? "완료" : errorCode(response);
        };

        CompletableFuture<String> first = CompletableFuture.supplyAsync(request);
        CompletableFuture<String> second = CompletableFuture.supplyAsync(request);

        assertThat(List.of(first.join(), second.join()))
                .contains("완료")
                .isSubsetOf("완료", ErrorCode.PAYMENT_CONFIRM_PENDING.getCode());
        assertThat(TOSS.approvedAmounts()).hasSize(1);
        assertThat(walletBalance()).isEqualTo(3_000L);
    }

    @Test
    @DisplayName("승인 중인 결제를 다시 요청하면 PG를 또 호출하지 않고 확인 중으로 답한다")
    void confirmWhileWaitingForPg_answersPending() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        List<String> second = new CopyOnWriteArrayList<>();
        TOSS.onRequest(() -> {
            TOSS.onRequest(() -> { });
            second.add(errorCode(confirmUnchecked(orderId, 10_000L)));
        });

        assertThat(confirm(orderId, 10_000L).getStatus()).isEqualTo(200);

        assertThat(second).containsExactly(ErrorCode.PAYMENT_CONFIRM_PENDING.getCode());
        assertThat(TOSS.approvedAmounts()).hasSize(1);
    }

    @Test
    @DisplayName("[4] 완료된 결제는 결제 전 취소가 늦게 도착해도 완료 상태를 유지한다")
    void completedPayment_isNotOverwrittenByLateCancel() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);

        cancelBeforePayment(orderId);

        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.COMPLETED);
    }

    @Test
    @DisplayName("[7] 예치금과 PG를 함께 쓰면 예치금 몫이 차감된다")
    void mixedPayment_withdrawsWalletShare() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 3_000L);

        confirm(orderId, 7_000L);

        assertThat(TOSS.approvedAmounts()).containsExactly(7_000L);
        assertThat(walletBalance()).isZero();
    }

    @Test
    @DisplayName("[9] 주문 금액과 다른 금액으로 승인을 요청하면 PG를 호출하지 않는다")
    void confirmWithDifferentAmount_doesNotCallPg() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);

        MockHttpServletResponse response = confirm(orderId, 100L);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(TOSS.approvedAmounts()).isEmpty();
    }

    @Test
    @DisplayName("예치금이 모자라면 PG를 호출하지 않는다")
    void insufficientWallet_doesNotCallPg() throws Exception {
        String orderId = givenPayment(10_000L, 7_000L, 1_000L);

        assertThat(errorCode(confirm(orderId, 7_000L))).isEqualTo(ErrorCode.WALLET_NOT_WITHDRAW.getCode());

        assertThat(TOSS.confirmedOrderNumbers()).isEmpty();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.REQUESTED);
        assertThat(walletBalance()).isEqualTo(1_000L);
    }

    @Test
    @DisplayName("없는 주문이나 결제 키가 빠진 요청은 PG를 호출하지 않고 오류로 답한다")
    void invalidRequest_doesNotCallPg() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);

        assertThat(errorCode(confirm("key", "ORDER-NONE", 10_000L))).isEqualTo(ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER.getCode());
        assertThat(errorCode(confirm("", orderId, 10_000L))).isEqualTo(ErrorCode.INVALID_REQUEST.getCode());

        assertThat(TOSS.confirmedOrderNumbers()).isEmpty();
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.REQUESTED);
    }

    @Test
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
    @DisplayName("[11] 이미 완료된 결제를 다시 승인 요청하면 성공으로 응답하고 PG를 다시 호출하지 않는다")
    void confirmCompletedPaymentAgain_returnsSuccess() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        confirm(orderId, 10_000L);

        MockHttpServletResponse response = confirm(orderId, 10_000L);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(TOSS.approvedAmounts()).hasSize(1);
    }

    @Test
    @DisplayName("[11] 취소된 결제의 승인 요청은 완료된 결제와 구분되는 오류로 응답한다")
    void confirmCanceledPayment_isDistinguishedFromCompleted() throws Exception {
        String orderId = givenPayment(10_000L, 10_000L, 0L);
        cancelBeforePayment(orderId);

        MockHttpServletResponse response = confirm(orderId, 10_000L);

        assertThat(response.getStatus()).isBetween(400, 499);
        assertThat(errorCode(response)).isEqualTo(ErrorCode.PAYMENT_CANCELED.getCode());
        // 프론트는 이 코드를 "이미 결제 완료"로 보고 성공 화면을 띄운다
        assertThat(response.getContentAsString()).doesNotContain(ErrorCode.PAYMENT_NOT_REQUEST.getCode());
    }

    @Test
    @DisplayName("예치금으로 결제하지 못한 주문은 한 번만 시도하고 실패를 알린다")
    void walletPaymentFailure_isReported() {
        givenPayment(1L, 1L, 9_000L); // 회원과 지갑을 만든다
        String orderId = "ORDER-WALLET-" + memberId;
        MarketOrderPaymentCompletedEvent event = new MarketOrderPaymentCompletedEvent(
                new OrderDto(memberId, memberId, "buyer", orderId, 10_000L));

        listener.handle(event);
        listener.handle(event);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        cancelBeforePayment(orderId); // 실패를 알게 된 market이 주문을 취소하면서 보낸다

        assertThat(walletBalance()).isEqualTo(9_000L);
        assertThat(statusOf(orderId)).isEqualTo(PaymentStatus.CANCELED);
        verify(eventPublisher).publish(argThat(published ->
                published instanceof PaymentFailedEvent failed && failed.payment().orderId().equals(orderId)));
    }

    @Test
    @DisplayName("없는 주문의 결제 전 취소는 오류로 끝낸다")
    void cancelBeforePayment_ofUnknownOrder_fails() {
        assertThatThrownBy(() -> cancelBeforePayment("ORDER-NONE"))
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER);
    }

    @Test
    @DisplayName("[15] 커넥션 풀 크기만큼 동시에 승인해도 서로 기다리다 멈추지 않고 결제 로그가 모두 저장된다")
    void concurrentApprovalsUpToPoolSize_doNotBlockEachOther() {
        String first = givenPayment(10_000L, 10_000L, 0L);
        useNewMember();
        String second = givenPayment(10_000L, 10_000L, 0L);
        long logsBefore = paymentLogRepository.count();
        // 두 승인이 모두 PG를 기다리는 상태에서 함께 다음 단계로 넘어가게 한다
        CyclicBarrier bothWaiting = new CyclicBarrier(2);
        TOSS.onRequest(() -> awaitAll(bothWaiting));

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> confirmUnchecked(first, 10_000L)),
                CompletableFuture.runAsync(() -> confirmUnchecked(second, 10_000L))).join();

        assertThat(statusOf(first)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(statusOf(second)).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(paymentLogRepository.count() - logsBefore).isEqualTo(2);
    }

    private MockHttpServletResponse confirmUnchecked(String orderId, Long amount) {
        try {
            return confirm(orderId, amount);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 확인 중으로 바뀐 지 이만큼 지난 것처럼 만든다. */
    private void pendingFor(String orderId, Duration elapsed) {
        jdbcTemplate.update("update payment_payments set updated_at = ? where order_id = ?",
                LocalDateTime.now().minus(elapsed), orderId);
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
}

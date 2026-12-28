package com.thock.back.payment.app;

import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.domain.EventType;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.Wallet;
import com.thock.back.payment.out.PaymentRepository;
import com.thock.back.payment.out.WalletRepository;
import com.thock.back.shared.payment.event.PaymentCompletedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 결제 승인 중 DB 작업만 담당한다.
 * PG 응답을 기다리는 동안 커넥션을 점유하지 않도록, 이 클래스에서는 PG를 호출하지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentConfirmTransaction {
    private final PaymentRepository paymentRepository;
    private final WalletRepository walletRepository;
    private final EventPublisher eventPublisher;

    /**
     * 승인을 요청하기 전에 예치금 몫을 출금하고 확인 중(PG_PENDING)으로 바꾼다.
     * 응답을 받지 못해도 PG에 조회할 수 있도록 결제 키를 함께 저장한다.
     *
     * @return 승인을 요청해야 하면 true, 이미 승인된 결제면 false
     */
    @Transactional
    public boolean start(String orderId, String paymentKey, Long amount) {
        Payment payment = findForUpdate(orderId);

        switch (payment.getStatus()) {
            case REQUESTED -> { }
            case PG_PENDING -> throw new CustomException(ErrorCode.PAYMENT_CONFIRM_PENDING);
            case COMPLETED, PARTIALLY_CANCELED, CANCELED_PENDING -> { return false; }
            case CANCELED, FAILED -> throw new CustomException(ErrorCode.PAYMENT_CANCELED);
        }
        if (!payment.getPgAmount().equals(amount)) {
            log.warn("결제 금액 불일치 - orderId={}, expected={}, actual={}", orderId, payment.getPgAmount(), amount);
            throw new CustomException(ErrorCode.TOSS_AMOUNT_NOT_MATCH);
        }

        if (payment.getWalletAmount() > 0) {
            Wallet wallet = findWallet(payment);
            wallet.withdrawBalance(payment.getWalletAmount());
            wallet.createBalanceLogEvent(payment.getWalletAmount(), EventType.주문_출금);
        }
        payment.updatePaymentKey(paymentKey);
        payment.updatePaymentStatus(PaymentStatus.PG_PENDING);
        return true;
    }

    /** PG가 승인한 결제를 완료한다. */
    @Transactional
    public void complete(String orderId, String paymentKey) {
        findConfirming(orderId, paymentKey).ifPresent(payment -> {
            payment.updatePaymentStatus(PaymentStatus.COMPLETED);
            payment.createPaymentLogEvent();
            eventPublisher.publish(new PaymentCompletedEvent(payment.toDto()));
        });
    }

    /** 승인되지 않은 결제를 되돌린다. 예치금 몫을 돌려주고, 기한 안에서 다시 결제할 수 있게 한다. */
    @Transactional
    public void revert(String orderId, String paymentKey) {
        findConfirming(orderId, paymentKey).ifPresent(payment -> {
            if (payment.getWalletAmount() > 0) {
                Wallet wallet = findWallet(payment);
                wallet.depositBalance(payment.getWalletAmount());
                wallet.createBalanceLogEvent(payment.getWalletAmount(), EventType.환불_입금);
            }
            payment.updatePaymentStatus(PaymentStatus.REQUESTED);
        });
    }

    // 승인 요청과 스케줄러가 같은 결제를 확정하려 할 수 있다. 먼저 확정한 쪽만 반영한다
    private Optional<Payment> findConfirming(String orderId, String paymentKey) {
        Payment payment = findForUpdate(orderId);
        if (!payment.isConfirming(paymentKey)) {
            log.warn("이미 확정된 결제라서 건너뜁니다 - orderId={}, status={}", orderId, payment.getStatus());
            return Optional.empty();
        }
        return Optional.of(payment);
    }

    private Payment findForUpdate(String orderId) {
        return paymentRepository.findByOrderIdForUpdate(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER));
    }

    private Wallet findWallet(Payment payment) {
        return walletRepository.findByHolderId(payment.getBuyer().getId())
                .orElseThrow(() -> new CustomException(ErrorCode.WALLET_NOT_FOUND));
    }
}

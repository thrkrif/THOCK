package com.thock.back.payment.app;

import com.thock.back.global.eventPublisher.EventPublisher;
import com.thock.back.global.exception.CustomException;
import com.thock.back.global.exception.ErrorCode;
import com.thock.back.payment.domain.EventType;
import com.thock.back.payment.domain.Payment;
import com.thock.back.payment.domain.PaymentRefund;
import com.thock.back.payment.domain.PaymentStatus;
import com.thock.back.payment.domain.RefundStatus;
import com.thock.back.payment.domain.Wallet;
import com.thock.back.payment.out.PaymentRefundRepository;
import com.thock.back.payment.out.PaymentRepository;
import com.thock.back.payment.out.WalletRepository;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.RefundResponseDto;
import com.thock.back.shared.payment.event.PaymentRefundCompletedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * 환불 중 DB 작업만 담당한다.
 * PG 응답을 기다리는 동안 커넥션을 점유하지 않도록, 이 클래스에서는 PG를 호출하지 않는다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentRefundTransaction {
    private final PaymentRepository paymentRepository;
    private final PaymentRefundRepository paymentRefundRepository;
    private final WalletRepository walletRepository;
    private final EventPublisher eventPublisher;

    /** 환불 요청을 저장한다. 실제 환불은 PaymentRefundScheduler가 이어서 처리한다. */
    @Transactional
    public void request(PaymentCancelRequestDto request) {
        // 같은 결제의 환불 요청이 겹쳐도 낸 돈보다 많이 받아들이지 않도록 잠근다
        Payment payment = paymentRepository.findByOrderIdForUpdate(request.orderId())
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_UNKNOWN_ORDER_NUMBER));

        if (payment.getStatus() != PaymentStatus.COMPLETED && payment.getStatus() != PaymentStatus.PARTIALLY_CANCELED) {
            log.warn("환불할 수 없는 결제입니다 - orderId={}, status={}", request.orderId(), payment.getStatus());
            throw new CustomException(ErrorCode.PAYMENT_NOT_COMPLETE);
        }
        if (request.cancelReason() == null) {
            throw new CustomException(ErrorCode.REFUND_NOT_CANCEL_REASON);
        }
        long refunded = payment.getRefundedAmount() + paymentRefundRepository.sumRequestedAmount(payment);
        // 전액 할인받은 주문은 0원을 환불 요청한다. 돌려줄 돈은 없지만 완료 이벤트가 있어야 주문의 취소가 끝난다
        if (request.amount() < 0 || refunded + request.amount() > payment.getAmount()) {
            log.warn("환불 금액이 올바르지 않습니다 - orderId={}, amount={}, paid={}, refunded={}",
                    request.orderId(), request.amount(), payment.getAmount(), refunded);
            throw new CustomException(ErrorCode.INVALID_REFUND_AMOUNT);
        }

        String refundId = request.refundId() != null ? request.refundId() : UUID.randomUUID().toString();
        long pgAmount = payment.pgBalanceAfter(refunded) - payment.pgBalanceAfter(refunded + request.amount());
        paymentRefundRepository.save(new PaymentRefund(payment, refundId, request.amount(), pgAmount, request.cancelReason()));
    }

    /** 처리할 차례인 환불을 가져온다. 이번에 끝내지 못하거나 서버가 종료돼도 이어서 처리하도록 다음 시도 시각을 먼저 저장한다. */
    @Transactional
    public Optional<PaymentRefund> start(Long id) {
        LocalDateTime now = LocalDateTime.now();
        Optional<PaymentRefund> due = paymentRefundRepository.findWithPayment(id).filter(refund -> refund.isDue(now));
        due.ifPresent(refund -> refund.startAttempt(now));
        return due;
    }

    /** 다음 시도에서 PG가 새 요청으로 처리하도록 멱등키를 바꾼다. */
    @Transactional
    public void renewIdempotencyKey(Long id) {
        paymentRefundRepository.findById(id).ifPresent(PaymentRefund::renewIdempotencyKey);
    }

    /** 환불을 완료한다. PG 몫은 이미 취소됐으므로 예치금 몫만 돌려준다. */
    @Transactional
    public void complete(Long id) {
        paymentRefundRepository.findWithPayment(id)
                .filter(refund -> refund.getStatus() == RefundStatus.REQUESTED)
                .ifPresent(this::complete);
    }

    private void complete(PaymentRefund refund) {
        Payment payment = refund.getPayment();
        Long memberId = payment.getBuyer().getId();

        if (refund.getWalletAmount() > 0) {
            Wallet wallet = walletRepository.findByHolderId(memberId)
                    .orElseThrow(() -> new CustomException(ErrorCode.WALLET_NOT_FOUND));
            wallet.depositBalance(refund.getWalletAmount());
            wallet.createBalanceLogEvent(refund.getWalletAmount(),
                    refund.getAmount().equals(payment.getAmount()) ? EventType.전체취소_입금 : EventType.부분취소_입금);
        }
        refund.complete();
        payment.refund(refund.getAmount());
        payment.createPaymentLogEvent();
        eventPublisher.publish(new PaymentRefundCompletedEvent(
                new RefundResponseDto(memberId, payment.getOrderId(), refund.getAmount(), refund.getRefundId())));
    }
}

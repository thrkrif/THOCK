package com.thock.back.payment.app;


import com.thock.back.payment.domain.EventType;
import com.thock.back.payment.domain.PaymentMember;
import com.thock.back.payment.domain.Wallet;
import com.thock.back.payment.domain.dto.request.PaymentConfirmRequestDto;
import com.thock.back.payment.domain.dto.response.PaymentConfirmResponseDto;
import com.thock.back.payment.domain.dto.response.PaymentLogResponseDto;
import com.thock.back.payment.domain.dto.response.RevenueLogResponseDto;
import com.thock.back.payment.domain.dto.response.WalletLogResponseDto;
import com.thock.back.shared.common.dto.DefaultResponseDto;
import com.thock.back.shared.market.dto.OrderDto;
import com.thock.back.shared.member.dto.MemberDto;
import com.thock.back.shared.payment.dto.PaymentCancelRequestDto;
import com.thock.back.shared.payment.dto.PaymentDto;
import com.thock.back.shared.payment.dto.WalletDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PaymentFacade {
    private final PaymentSyncMemberUseCase paymentSyncMemberUseCase;
    private final PaymentSupport paymentSupport;
    private final PaymentCreateLogUseCase paymentCreateLogUseCase;
    private final PaymentRequestedOrderPaymentUseCase paymentRequestedOrderPaymentUseCase;
    private final PaymentCompletedOrderPaymentUseCase paymentCompletedOrderPaymentUseCase;
    private final PaymentSettlementCompleteUseCase paymentSettlementCompleteUseCase;
    private final PaymentFindUseCase paymentFindUseCase;
    private final PaymentConfirmUseCase paymentConfirmUseCase;
    private final PaymentCancelBeforePaymentUseCase paymentCancelBeforePaymentUseCase;
    private final PaymentRefundTransaction paymentRefundTransaction;
    private final PaymentAccountWithdrawUseCase paymentAccountWithdrawUseCase;

    @Transactional
    public PaymentMember syncMember(MemberDto member){
        return paymentSyncMemberUseCase.syncMember(member);
    }

    @Transactional
    public void requestedOrderPayment(OrderDto order, Long pgPaymentAmount) {
        paymentRequestedOrderPaymentUseCase.requestedOrderPayment(order, pgPaymentAmount);
    }

    // PG사 안 거치고 바로 예치금에서 해결 가능할 때
    @Transactional
    public void completedOrderPayment(OrderDto order) {
        paymentCompletedOrderPaymentUseCase.completedOrderPayment(order);
    }

    // 요청을 저장만 한다. PG 취소는 PaymentRefundScheduler가 트랜잭션 밖에서 처리한다
    @Transactional
    public void requestRefund(PaymentCancelRequestDto dto) {
        paymentRefundTransaction.request(dto);
    }

    @Transactional
    public void addRevenueLog(WalletDto wallet, EventType eventType, Long amount) {
        paymentCreateLogUseCase.saveRevenueLog(wallet, eventType, amount);
    }

    @Transactional
    public void addBalanceLog(WalletDto wallet, EventType eventType, Long amount) {
        paymentCreateLogUseCase.saveBalanceLog(wallet, eventType, amount);
    }

    @Transactional
    public void addPaymentLog(PaymentDto payment) {
        paymentCreateLogUseCase.savePaymentLog(payment);
    }

    @Transactional(readOnly = true)
    public WalletDto walletFindByMemberId(Long memberId) {
        return paymentFindUseCase.walletFindByMemberId(memberId);
    }

    @Transactional(readOnly = true)
    public WalletLogResponseDto getWalletLog(Long memberId) {
        return paymentFindUseCase.getWalletLog(memberId);
    }

    @Transactional(readOnly = true)
    public PaymentLogResponseDto getPaymentLog(Long memberId) {
        return paymentFindUseCase.getPaymentLog(memberId);
    }

    @Transactional(readOnly = true)
    public RevenueLogResponseDto getRevenueLog(Long memberId) {
        return paymentFindUseCase.getRevenueLog(memberId);
    }

    @Transactional
    public void completeSettlementPayment(Long memberID, Long amount) {
        paymentSettlementCompleteUseCase.completeSettlementPayment(memberID, amount);
    }

    @Transactional
    public DefaultResponseDto accountWithdraw(Long memberId, Long amount) {
        return paymentAccountWithdrawUseCase.accountWithdraw(memberId, amount);
    }

    // PG 응답을 기다리는 동안 커넥션을 점유하지 않도록 트랜잭션을 걸지 않는다
    public PaymentConfirmResponseDto confirmPayment(PaymentConfirmRequestDto request) {
        return paymentConfirmUseCase.confirmPayment(request);
    }

    @Transactional
    public void canceledBeforePayment(String orderId) {
        paymentCancelBeforePaymentUseCase.cancelBeforePayment(orderId);
    }
}

package com.goodsup.demo.payment.service;

import com.goodsup.demo.common.apiResponse.ErrorCode;
import com.goodsup.demo.common.exception.GoodsException;
import com.goodsup.demo.payment.domain.Payment;
import com.goodsup.demo.payment.domain.PaymentRepository;
import com.goodsup.demo.payment.domain.enums.PaymentStatus;
import com.goodsup.demo.payment.domain.enums.PgChargeStatus;
import com.goodsup.demo.payment.domain.enums.SuccessOutcome;
import com.goodsup.demo.payment.dto.ParticipantOrder;
import com.goodsup.demo.payment.dto.PaymentChargeSnapshot;
import com.goodsup.demo.payment.dto.response.PaymentResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    private final PaymentRepository paymentRepository;

    @Transactional
    public void createRequestedPaymentsForFunding(Long goodsFundingId, List<ParticipantOrder> participantOrders) {
        Set<Long> existingOrderIds = new HashSet<>(paymentRepository.findOrderIdsByGoodsFundingId(goodsFundingId));
        for (ParticipantOrder participantOrder : participantOrders) {
            if (existingOrderIds.contains(participantOrder.orderId())) {
                continue;
            }
            Payment payment = Payment.builder()
                    .orderId(participantOrder.orderId())
                    .goodsFundingId(goodsFundingId)
                    .amount(participantOrder.amount())
                    .paymentMethod(participantOrder.paymentMethod())
                    .build();
            paymentRepository.save(payment);
        }
    }

    @Transactional(readOnly = true)
    public List<Long> findRequestedPaymentIdsByGoodsFundingId(Long goodsFundingId) {
        return paymentRepository.findIdsByGoodsFundingIdAndStatus(goodsFundingId, PaymentStatus.REQUESTED);
    }

    @Transactional(readOnly = true)
    public PaymentChargeSnapshot loadForCharge(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new GoodsException(ErrorCode.ENTITY_NOT_FOUND));
        return PaymentChargeSnapshot.from(payment);
    }

    @Transactional
    public SuccessOutcome markSucceeded(Long paymentId, String pgTransactionId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new GoodsException(ErrorCode.ENTITY_NOT_FOUND));
        return payment.markSucceeded(pgTransactionId);
    }

    @Transactional
    public void markAllRemainingRequestedAsFailed(Long goodsFundingId) {
        paymentRepository.failRequestedByGoodsFundingId(goodsFundingId, LocalDateTime.now());
    }

    @Transactional(readOnly = true)
    public PaymentResponse getByOrderId(Long orderId) {
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new GoodsException(ErrorCode.ENTITY_NOT_FOUND));
        return PaymentResponse.from(payment);
    }

    @Transactional
    public void applyWebhookResult(Long orderId, PgChargeStatus status, String pgTransactionId) {
        Long paymentId = paymentRepository.findByOrderId(orderId)
                .map(Payment::getId)
                .orElseThrow(() -> new GoodsException(ErrorCode.ENTITY_NOT_FOUND));
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new GoodsException(ErrorCode.ENTITY_NOT_FOUND));

        switch (status) {
            case SUCCESS -> {
                if (payment.markSucceeded(pgTransactionId) == SuccessOutcome.CONFLICT) {
                    log.error("웹훅은 SUCCESS인데 결제에 반영하지 못함(다른 승인으로 이미 성공했거나 다른 상태) - "
                                    + "수동 확인 필요: orderId={}, paymentId={}, 현재 상태={}, 저장된 pgTransactionId={}, 웹훅 pgTransactionId={}",
                            orderId, paymentId, payment.getStatus(), payment.getPgTransactionId(), pgTransactionId);
                }
            }
            case FAILURE -> payment.markFailed();
            case PENDING -> { }
        }
    }
    @Transactional(readOnly = true)
    public boolean hasPaymentsForFunding(Long goodsFundingId) {
        return paymentRepository.existsByGoodsFundingId(goodsFundingId);
    }
}

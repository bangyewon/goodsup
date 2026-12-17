package com.goodsup.demo.payment.dto;

import com.goodsup.demo.payment.domain.Payment;
import com.goodsup.demo.payment.domain.enums.PaymentMethod;
import com.goodsup.demo.payment.domain.enums.PaymentStatus;

public record PaymentChargeSnapshot(Long paymentId, Long orderId, int amount, PaymentMethod paymentMethod,
                                    boolean alreadyTerminal) {

    public static PaymentChargeSnapshot from(Payment payment) {
        return new PaymentChargeSnapshot(payment.getId(), payment.getOrderId(), payment.getAmount(),
                payment.getPaymentMethod(), payment.getStatus() != PaymentStatus.REQUESTED);
    }
}

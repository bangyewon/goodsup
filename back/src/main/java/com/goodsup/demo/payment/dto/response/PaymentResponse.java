package com.goodsup.demo.payment.dto.response;

import com.goodsup.demo.payment.domain.Payment;
import com.goodsup.demo.payment.domain.enums.PaymentMethod;
import com.goodsup.demo.payment.domain.enums.PaymentStatus;

public record PaymentResponse(
        Long id,
        Long orderId,
        int amount,
        PaymentMethod paymentMethod,
        PaymentStatus status,
        String pgTransactionId
) {
    public static PaymentResponse from(Payment payment) {
        return new PaymentResponse(
                payment.getId(),
                payment.getOrderId(),
                payment.getAmount(),
                payment.getPaymentMethod(),
                payment.getStatus(),
                payment.getPgTransactionId()
        );
    }
}

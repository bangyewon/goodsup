package com.goodsup.demo.payment.dto;

import com.goodsup.demo.payment.domain.enums.PaymentMethod;

public record ParticipantOrder(Long orderId, int amount, PaymentMethod paymentMethod) {
}

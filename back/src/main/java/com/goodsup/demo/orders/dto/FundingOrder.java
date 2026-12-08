package com.goodsup.demo.orders.dto;

import com.goodsup.demo.payment.domain.PaymentMethod;

public record FundingOrder(Long orderId, int quantity, PaymentMethod paymentMethod) {
}

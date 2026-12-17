package com.goodsup.demo.payment.domain.enums;

public enum PaymentStatus {
    // 실제 돈이 어떻게 처리됐는지에 대한 상태값
    REQUESTED,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    REFUNDED
}

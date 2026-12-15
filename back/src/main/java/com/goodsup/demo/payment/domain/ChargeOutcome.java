package com.goodsup.demo.payment.domain;

public enum ChargeOutcome {
    // 결제 한건에 대한 상태값
    DONE,
    AWAITING_PG,
    RETRY_NEEDED
}

package com.goodsup.demo.payment.domain.enums;

public enum RetryOutcome {
    SCHEDULED, // 재시도 예약됨
    EXHAUSTED, // 재시도 소진으로 실패 확정
    NOT_OWNER // 소유권 없음
}

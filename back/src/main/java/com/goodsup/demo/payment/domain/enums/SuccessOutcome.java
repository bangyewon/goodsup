package com.goodsup.demo.payment.domain.enums;

public enum SuccessOutcome {
    // PG 승인 반영 결과 — 같은 승인이 다시 온 정상 재생(REPLAYED)과 이중 승인 의심(CONFLICT)을 구분해 info/error 로그를 나누는 용도
    APPLIED,  // REQUESTED → SUCCEEDED로 새로 반영
    REPLAYED, // 이미 같은 승인번호로 SUCCEEDED (멱등키 재생·중복 웹훅)
    CONFLICT  // 다른 승인번호로 SUCCEEDED이거나 다른 상태 — 이중 승인 또는 돈은 나갔는데 실패 처리된 결제
}

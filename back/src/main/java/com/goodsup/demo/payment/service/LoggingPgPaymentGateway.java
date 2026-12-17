package com.goodsup.demo.payment.service;

import com.goodsup.demo.payment.dto.request.PgChargeRequest;
import com.goodsup.demo.payment.dto.PgChargeResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class LoggingPgPaymentGateway implements PgPaymentGateway {

    // ponytail: 인메모리·무제한. 재시작 시 소실. 같은 프로세스 안의 재시도만 보장. 실제 PG 연동(#9) 시 교체예정
    private record Approval(PgChargeRequest request, PgChargeResult result) {}

    private final Map<String, Approval> approvals = new ConcurrentHashMap<>();

    @Override
    public PgChargeResult charge(PgChargeRequest request) {
        // 이 mock은 항상 SUCCESS라 전부 저장됨
        Approval fresh = new Approval(request, PgChargeResult.success("PG-" + UUID.randomUUID()));
        Approval existing = approvals.putIfAbsent(request.idempotencyKey(), fresh);
        boolean replayed = existing != null;
        Approval approval = replayed ? existing : fresh;

        if (!samePayload(approval.request(), request)) {
            // 실제 PG의 키-요청 불일치 거절을 흉내 냄. 전용 예외·처리 경로는 #9에서 PG 응답을 확인한 뒤 정할 예정(ADR-0007).
            throw new IllegalStateException("같은 멱등키에 다른 요청: idempotencyKey=%s, 승인된 요청=%s, 이번 요청=%s"
                    .formatted(request.idempotencyKey(), approval.request(), request));
        }
        log.info("PG 결제 승인 요청(placeholder): orderId={}, amount={}, idempotencyKey={}, pgTransactionId={}, replayed={}",
                request.orderId(), request.amount(), request.idempotencyKey(), approval.result().pgTransactionId(), replayed);
        return approval.result();
    }

    private static boolean samePayload(PgChargeRequest a, PgChargeRequest b) {
        return a.orderId().equals(b.orderId()) && a.amount() == b.amount() && a.paymentMethod() == b.paymentMethod();
    }
}

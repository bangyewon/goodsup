# ADR 0008: Payment 레코드 생성을 참여 트랜잭션에서 outbox 컨슈머(릴레이)로 이전

- 상태: 결정됨 (2026-12-08 사용자 확정, 구현 전 — 실험 결과로 성능 가설 확인 필요)
- 작성일: 2026-12-07
- 관련 이슈: #19
- 관련 ADR: [0001](./0001-concurrency-control-strategy.md), [0003](./0003-payment-timing-strategy.md),
  [0004](./0004-payment-fanout-trigger-strategy.md), [0005](./0005-partial-fanout-failure-refund-strategy.md),
  [0007](./0007-payment-charge-claim-and-idempotency.md)

## 배경

ADR-0003(목표 달성 후 결제)과 ADR-0004(outbox 폴링 릴레이)에 따라, 목표 수량을 채우는 **마지막 참여 요청**의
트랜잭션(`OrderService.participateGoodsFunding`, `READ_COMMITTED`)은 다음을 모두 수행한다.

1. 공구 row 비관적 락 획득 → `FINISHED` 전이 + 마지막 주문 저장
2. 공구의 **전체 주문 N건 조회** (`findAllByGoodsFundingId`)
3. **Payment N건 INSERT** (`PaymentService.createRequestedPaymentsForFunding`, 상태 `REQUESTED`)
4. outbox 이벤트 1건 INSERT (`recordPaymentFanOutRequested`)

릴레이(`PaymentFanOutRelayScheduler`)는 outbox를 claim한 뒤 **이미 존재하는** REQUESTED Payment를 조회해
PG를 호출할 뿐, Payment 행은 만들지 않는다.

### 문제

- 2·3번은 N(= 목표 수량 이하의 주문 수)에 비례한다. 이 비용이 마지막 참여자 **한 명의 응답 시간**에 얹힌다.
- 그 요청이 공구 row 락을 쥔 채 이 작업을 하므로, 그 시간 동안 같은 공구로 들어오는 다른 요청도 대기한다.
- 반면 4번(outbox 1건)은 상수 비용이고, 1번과 4번은 "상태 확정과 후속 작업 필요 사실의 기록을 원자적으로 묶는다"는
  outbox 패턴의 본질이라 같은 트랜잭션에 있어야 한다. **2·3번은 그 원자성에 필수가 아니다.**
  outbox 행만 있으면 Payment 생성은 나중에 해도 유실되지 않는다.
- 일반적인 outbox 결제 구조는 Payment 레코드를 컨슈머에서 만든다. 현재 구조는 이 점에서 다르다.

> 이 ADR은 "마지막 참여자 부담"만 다룬다. PG 대기 건을 재승인 대신 상태 조회로 확인하는 문제(중복 호출 우려)는
> 참여 요청 지연과 무관한 정합성 문제이므로 ADR-0007과 후속 ADR에서 별도로 다룬다.

## 결정안

**Payment 생성을 outbox 릴레이로 옮긴다.** 별도 대안 비교는 하지 않는다. 구조(outbox + 폴링 릴레이)는 ADR-0004에서
이미 확정됐고, 참여 커밋 후 이벤트(`AFTER_COMMIT`)로 생성하는 방식은 ADR-0004가 제외한 dual-write 구멍 때문에 후보가 아니다.
현행(참여 트랜잭션에서 생성)은 대안이 아니라 아래 실험의 **측정 기준선**이다.

### 설계

**참여 트랜잭션** (`OrderService.participateGoodsFunding`)
- `FINISHED` 전이 시 `outboxEventService.recordPaymentFanOutRequested`만 호출한다. 주문 조회·Payment 생성 제거.
- `OrderService`가 `PaymentService`에 의존하지 않게 된다(클래스 기준). 단 `OrderService`는 여전히 `OutboxEventService`(payment 패키지)에 의존하고, 릴레이가 새로 `OrderService`에 의존하므로 **패키지 기준으로는 `orders` ↔ `payment` 양방향 의존이 남는다.**

**릴레이** (`PaymentFanOutRelayScheduler.processOne`)
```
tryClaim → [신규] Payment 멱등 생성 → findRequestedPaymentIds → charge 루프 → 결과별 outbox 전이
```
- 주문 정보는 `OrderService`에 조회 메서드를 노출해 가져온다(서비스 간 Repository 직접 접근 금지 규칙. 기존
  `findParticipantUserIds`와 같은 방식). 금액 계산에 필요한 공구 가격은 `GoodsFundingService`를 통해 얻는다.
- Payment 생성은 `PaymentService`의 **별도 `@Transactional` 메서드 한 번**(N건을 한 트랜잭션)으로 수행한다.
  릴레이 클래스 전체에는 트랜잭션을 걸지 않는다(기존 패턴 유지, PG 호출 구간이 트랜잭션 밖이라는 규칙 유지).

**멱등 생성** (릴레이 재시도·lease 만료 후 재claim 시 중복 생성 방지)
- 이미 `uk_payment_order_id` unique 제약이 있다. 이를 최종 방어선으로 삼는다.
- 생성 전에 해당 공구의 기존 Payment `order_id`를 조회해 **없는 주문만** INSERT한다.
- 두 워커가 동시에 생성하려는 경우(A2류 lease 재claim 경합) 한쪽은 unique 위반(`DataIntegrityViolationException`)으로
  트랜잭션이 롤백된다. 이 트랜잭션은 rollback-only라 `PaymentService` 안에서는 이어갈 수 없으므로(`REQUIRES_NEW`로
  감싸는 것은 과함) **처리 위치는 릴레이(`processOne`)이며, 아래 "실패 처리"의 `DataAccessException` 경로에 포함**한다.
  별도 분기는 두지 않는다. 다음 시도에서는 기존 행을 건너뛰어 성공한다.
- 한계: 정상 경합 한 번에도 재시도 횟수(`attemptCount`)를 하나 소모한다. lease 재claim 경합은 드물어 감수한다.

**실패 처리 (예외 경로)**
- `processOne`에서 Payment 생성 호출을 감싸 **`DataAccessException`만** 잡고 `outboxEventService.markPendingForRetry`
  (지수 백오프, `MAX_ATTEMPTS`)로 보낸다. 오류 메시지는 기존 "일부 결제 미완료"와 구분되게 "Payment 생성 실패"로 남긴다.
  생성 단계에서 재시도할 가치가 있는 실패는 DB 계열(연결 끊김, 데드락, unique 위반)이다.
- `GoodsException`(주문/공구 조회 실패 등)은 재시도해도 소용없으므로 잡지 않고 그대로 올린다.
- 이 경로를 명시하지 않으면 예외가 `runOnce`의 `catch (RuntimeException)`까지 올라가 `log.warn`만 남고, outbox는
  PROCESSING으로 남아 `attemptCount`도 백오프도 없이 lease 만료(90분) 후에야 재시도된다.
- `markPendingForRetry`는 PROCESSING이 아니면 `IllegalStateException`을 던진다. 다른 워커가 이미 처리한 이벤트에 이
  호출이 가는 경합은 ADR-0004 A2와 같은 유형이므로 실험 4에서 확인한다.
- **새 종결 상태 주의**: 재시도 소진 시 현재 `markAllRemainingRequestedAsFailed`는 REQUESTED Payment를 FAILED로
  바꾸는데, 생성은 한 트랜잭션이라 실패 시 Payment가 0건이다. 이 경우 공구는 `FINISHED`인데 결제 기록이 없는 상태가
  되므로 `log.error`로 남기고 운영자가 인지할 수 있어야 한다. (결정 1번)

## 트레이드오프

- 얻는 것: 마지막 참여자의 응답·락 점유가 일반 참여자와 같은 상수 비용이 된다(가설, 실측 전). `OrderService → PaymentService` 클래스 의존이 사라진다(패키지 간 양방향 의존은 남음).
- 잃는 것: `FINISHED`와 Payment 존재의 **원자성**(outbox가 "생성 예정"을 보증), 결제 가시화가 릴레이 주기(기본 1분)만큼 지연, 릴레이에 멱등 생성 책임 추가, 실패 모드가 "참여 전체 롤백"에서 "`FINISHED` 확정 후 생성 재시도"로 변경.

## 실험 설계 (구현 단계에서 `adversarial-test-log-payment.md`에 기록)

CLAUDE.md의 검증 순서에 따라, 아래는 **가설**이며 결과는 실측 후에만 결정 근거로 쓴다.

1. **효과 측정(성능)**: 목표 수량 N을 달리해(예: 10 / 100 / 500) 마지막 참여 요청의 응답 시간과 공구 락 점유
   시간을 현행(기준선)과 변경 후를 비교한다. 로컬 MySQL Testcontainers 기준 상대 비교이며 절대값은 프로덕션 근거로 쓰지 않는다.
   가설: 현행은 N에 비례해 증가하고 변경 후는 평탄하다. **측정으로 확인되지 않으면 이 변경의 근거가 약해진다.**
2. **멱등성**: 릴레이를 같은 outbox 이벤트에 대해 두 번 실행(또는 두 워커 동시 실행)해도 Payment가 정확히 N건인가.
3. **생성 실패·복구**: 생성은 한 트랜잭션이라 "일부만 생성된 상태"는 DB에 남지 않는다. 실패 주입은
   `PaymentRepository`를 `@MockitoSpyBean`으로 감싸 k번째 `save`에서 예외를 던지게 한다.
   (a) 실패 시 해당 공구의 Payment가 0건이다(원자성).
   (b) 같은 실패에서 outbox가 PENDING으로 돌아가고 `attemptCount`가 1 늘며 `nextAttemptAt`이 백오프만큼 미래다
   (90분 lease 만료까지 PROCESSING으로 방치되지 않는다).
   (c) 다음 실행에서 정확히 N건이 만들어진다.
   (d) 생성 커밋 후 charge 전에 크래시해 재claim되면 생성은 건너뛰고 charge만 이어진다.
   보조: Payment가 일부 미리 존재하는 상태(데이터 직접 삽입)에서 존재 필터가 없는 주문만 생성하는지.
4. **lease 만료 경합**: A2 시나리오처럼 두 워커가 같은 이벤트를 재claim할 때 unique 위반이 `DataAccessException`
   경로로 처리되어 최종 Payment가 정확히 N건이고, PG 이중 호출로 번지지 않는가(ADR-0007의 선점과 함께 검증).
   이미 다른 워커가 처리한 이벤트에 `markPendingForRetry`가 가서 `IllegalStateException`이 전파되지 않는지도 확인한다.
5. **불변식(jqwik)**: 처리 완료된 공구에서 "Payment 건수 = 주문 건수", "Payment 금액 합계 = Σ(수량 × 가격)",
   "한 주문당 Payment ≤ 1".
6. **회귀**: `OrderConcurrencyIntegrationTest`, `PaymentFanOutRelayConcurrencyTest`, `OrderSnapshotConsistencyIntegrationTest`
   중 "참여 직후 Payment가 존재한다"를 가정한 단언은 변경 후 "릴레이 1회 실행 후 존재"로 바꿔야 한다.

## 확정된 제약

- **금액 산정**: 현재는 `FINISHED` 시점(`completeFunding`)에 `주문 수량 × goodsFunding.getPrice()`로 계산한다.
  `GoodsFunding.price`는 생성자에서만 설정되고 변경 메서드가 없어 **현재 코드상 불변**이므로, 릴레이 시점에 계산해도
  금액은 같다. 단, 가격 수정 기능을 추가하면 주문에 가격 스냅샷을 저장해야 한다(그 변경 시 이 ADR을 다시 본다).

## 결정

1. **생성 재시도 소진 시**: `log.error`만 남기고 공구 상태는 바꾸지 않는다. outbox 행이 `FAILED`로 남아 운영 신호가 된다.
   - 근거: ADR-0005의 환불 경로는 결제에 성공한 건이 있을 때를 위한 것이고, 생성 단계 소진은 결제 시도 자체가 없어 환불 대상이 없다.
     공구를 `FAILED`로 되돌리면 확정 후 상태 전이 불변식과 충돌하고, 새 공구 상태 추가는 `FINISHED`를 가정한 코드 전체에 영향이 간다.
   - 복구: 해당 outbox를 `PENDING`으로 되돌린다(생성이 멱등이라 안전).
   - 한계: 알림·자동 복구가 없어 로그를 놓치면 `FINISHED`인데 결제가 시작되지 않은 공구가 남을 수 있다. 필요해지면 별도 ADR.
2. **결제 조회 API**: `ENTITY_NOT_FOUND`를 그대로 허용한다(API 변경 없음). `RECRUITING` 동안에도 이미 Payment가 없어 같은 404가
   나오므로 "아직 결제가 없다"는 기존 의미가 최대 릴레이 주기만큼 늘어날 뿐이다. 한계: 클라이언트는 "생성 대기"와 "주문 없음"을
   구분하지 못한다. 구분이 필요해지면 그때 응답을 추가한다.
3. **릴레이 cron**: 기본 1분을 유지한다. 현행에서도 결제는 다음 릴레이 실행에서 시작되며, 변경 후에도 같은 실행에서 생성과
   결제가 이어지므로 결제 시작 시점은 늦어지지 않는다. 달라지는 것은 Payment 행의 가시화 시점과 한 번의 실행 시간이다.
   값은 `goodsup.payment.fanout-relay.cron` 설정으로 조정할 수 있다.

(미정 — 위 미결정 사항과 실험 결과를 확인한 뒤 확정)

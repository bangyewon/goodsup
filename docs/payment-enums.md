# 결제 enum 정리

결제 enum의 값, 분류, 연결 관계를 정리한다.
enum은 `back/src/main/java/com/goodsup/demo/payment/domain/enums/`에 있다.
**enum 값을 추가·변경·삭제하면 이 문서도 같이 고친다.**

## 값 한눈에 보기

| enum | 답하는 질문 | 값 | 뜻 |
|---|---|---|---|
| `PaymentStatus` | 이 결제의 돈은 어떻게 됐나 | `REQUESTED` | 청구 대상, 결과 미확정 |
| | | `SUCCEEDED` | 승인 반영됨 |
| | | `FAILED` | 실패 확정 |
| | | `CANCELLED` | 미사용 |
| | | `REFUNDED` | 미사용 |
| `OutboxEventStatus` | 공구 결제 작업이 어디까지 갔나 | `PENDING` | 처리 대기, 재시도·재확인 대기 |
| | | `PROCESSING` | 워커가 점유 중 |
| | | `PROCESSED` | 모든 결제가 더 청구할 것 없음 |
| | | `FAILED` | 재시도 소진, 다시 처리하지 않음 |
| `PaymentMethod` | 무엇으로 결제하나 | `CARD` | 카드 |
| | | `VIRTUAL_ACCOUNT` | 가상계좌 |
| `OutboxEventType` | 무슨 작업인가 | `PAYMENT_FANOUT_REQUESTED` | 공구 참여자 결제 요청 |
| `PgChargeStatus` | PG가 뭐라고 했나 | `SUCCESS` | 승인 |
| | | `PENDING` | 대기(입금 전 등) |
| | | `FAILURE` | 실패 |
| `SuccessOutcome` | 승인을 반영해 보니 어땠나 | `APPLIED` | 새로 반영 |
| | | `REPLAYED` | 같은 승인이 이미 반영됨 |
| | | `CONFLICT` | 저장된 상태와 어긋남, 수동 확인 |
| `ChargeOutcome` | 스케줄러가 이 결제를 어떻게 할까 | `DONE` | 더 청구하지 않음(성공이라는 뜻 아님) |
| | | `AWAITING_PG` | 나중에 재확인 |
| | | `RETRY_NEEDED` | 재시도 필요 |
| `RetryOutcome` | 재시도 예약이 어떻게 됐나 | `SCHEDULED` | 예약됨 |
| | | `EXHAUSTED` | 재시도 소진 |
| | | `NOT_OWNER` | 점유한 워커가 아니라 변경 없음 |

## 분류

| 종류 | enum | DB 저장 | 누가 정하나 |
|---|---|---|---|
| 저장되는 상태 | `PaymentStatus`, `OutboxEventStatus` | O | 아래 "상태 전이" 참고 |
| 분류 속성 | `PaymentMethod`, `OutboxEventType` | O | 생성할 때 정해지고 바뀌지 않음 |
| 외부 응답 | `PgChargeStatus` | X | PG (응답·웹훅) |
| 호출 한 번의 결과 | `SuccessOutcome`, `ChargeOutcome`, `RetryOutcome` | X | 메서드 반환값 |

## 결제 한 건의 흐름 (스케줄러)

`PgChargeStatus` → `SuccessOutcome`(SUCCESS일 때만) → `PaymentStatus` → `ChargeOutcome`

| PG 응답 | `SuccessOutcome` | `PaymentStatus` | `ChargeOutcome` |
|---|---|---|---|
| `SUCCESS` | `APPLIED` | `SUCCEEDED`로 변경 | `DONE` |
| `SUCCESS` | `REPLAYED` (info 로그) | 그대로 | `DONE` |
| `SUCCESS` | `CONFLICT` (error 로그, 수동 확인) | 그대로 | `DONE` |
| `SUCCESS`인데 DB 반영 중 예외 | - | `REQUESTED` 유지(롤백) | 없음 — 예외가 루프를 끊음 |
| `PENDING` | - | `REQUESTED` 유지 | `AWAITING_PG` |
| `FAILURE`, 호출 예외 | - | `REQUESTED` 유지 | `RETRY_NEEDED` |

PG를 호출하기 전에 이미 `REQUESTED`가 아니면 호출 없이 `DONE`이다. `DONE`은 "성공"이 아니라 "더 청구하지 않음"이다.

`SUCCESS`인데 DB 반영 중 예외가 나면 같은 공구의 남은 결제는 이번 회차에 호출되지 않고, outbox는 아래 "예상치 못한 예외" 경로로 간다(A8).

공구의 모든 결제를 처리한 뒤 outbox는 다음 순서로 정해진다.

1. 전부 `DONE` → `PROCESSED`
2. 하나라도 `AWAITING_PG` → `PENDING` (30분 뒤 재확인, 재시도 횟수 안 늘림)
3. 그 외 → 재시도. `RetryOutcome`이 `SCHEDULED`면 `PENDING`, `EXHAUSTED`면 `FAILED`로 바뀌고 남은 `REQUESTED` 결제를 `FAILED` 처리, `NOT_OWNER`면 아무것도 안 함

1~3 모두 점유한 워커(`claimedBy`)일 때만 상태가 바뀐다. 아니면 아무것도 바꾸지 않고 info 로그만 남긴다.

2번은 `RETRY_NEEDED`가 섞여 있어도 적용된다. 그래서 입금 대기 결제가 풀리지 않는 동안 실패한 결제는
재시도 횟수가 늘지 않고 30분마다 다시 시도된다(알려진 문제, 미해결).

처리 중 예상치 못한 예외(A8 포함)가 나도 재시도 경로를 탄다. 다만 재시도가 소진되면 outbox만 `FAILED`가 되고,
결제는 `FAILED`로 바꾸지 않고 error 로그만 남긴다(수동 확인). PG 승인은 났는데 DB 반영만 실패했을 수 있어서,
일괄 `FAILED`로 덮으면 돈은 나갔는데 실패로 기록되기 때문이다.

## 웹훅으로 결과가 올 때

| 웹훅 상태 | 처리 | `PaymentStatus` |
|---|---|---|
| `SUCCESS` | `markSucceeded` → `SuccessOutcome` (`CONFLICT`면 error 로그) | `REQUESTED`였으면 `SUCCEEDED` |
| `FAILURE` | `markFailed` | `REQUESTED`였으면 `FAILED`, 아니면 그대로 |
| `PENDING` | 아무것도 안 함 | 그대로 |

웹훅은 outbox를 건드리지 않는다. 다음 재확인(또는 재시도) 때 남은 `REQUESTED` 결제가 없으면 그 회차에서 `PROCESSED`가 된다.

## 상태 전이

### `PaymentStatus`

| 전이 | 바꾸는 곳 |
|---|---|
| (생성) → `REQUESTED` | `PaymentService.createRequestedPaymentsForFunding` (스케줄러가 그 공구를 처음 처리할 때) |
| `REQUESTED` → `SUCCEEDED` | `Payment.markSucceeded` (스케줄러, 웹훅) |
| `REQUESTED` → `FAILED` | `Payment.markFailed` (웹훅) |
| `REQUESTED` → `FAILED` (일괄) | `PaymentRepository.failRequestedByGoodsFundingId` (스케줄러, 재시도 소진 시) — 벌크 JPQL이라 `markFailed`를 거치지 않음 |

`CANCELLED`, `REFUNDED`는 미사용이다(ADR-0005 후속).

### `OutboxEventStatus`

| 전이 | 바꾸는 곳 (`OutboxEvent`) |
|---|---|
| (생성) → `PENDING` | `forPaymentFanOut` (마지막 참여로 공구가 `FINISHED`가 될 때, 참여 트랜잭션 안) |
| `PENDING` → `PROCESSING` | `claim` (실행 시각이 된 것) |
| `PROCESSING` → `PROCESSING` | `claim` (lease 90분이 만료된 것을 다른 워커가 가져감) |
| `PROCESSING` → `PROCESSED` | `markProcessed` |
| `PROCESSING` → `PENDING` | `markPendingRecheck`, `markPendingForRetry` |
| `PROCESSING` → `FAILED` | `markPendingForRetry` (재시도 소진) |

`PROCESSED`, `FAILED`에서 나가는 전이는 없다.

## 새 enum을 추가하는 기준

결과 enum은 **호출한 쪽이 그 값에 따라 다른 처리를 할 때만** 만든다. 다른 처리에는 상태 변경·재시도뿐 아니라
로그 레벨 구분(info/error)도 포함한다. 아니면 `boolean`이나 `void`로 둔다.
 
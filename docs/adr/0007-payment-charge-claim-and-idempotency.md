# ADR 0007: 결제 단위 PG 호출 선점과 멱등키 기반 이중 결제 방지

- 상태: 논의 중 (구현 전 초안 — 사람 확인 필요, 아직 코드 작성 안 함)
- 작성일: 2026-12-03
- 관련 이슈: #9
- 관련 ADR: [0004](./0004-payment-fanout-trigger-strategy.md), [0005](./0005-partial-fanout-failure-refund-strategy.md),
  [0006](./0006-pending-payment-state-and-timeout-policy.md)

## 배경

ADR-0004의 실측(적대적 테스트 A2, `docs/experiments/adversarial-test-log-payment.md`)에서, outbox lease가
만료돼 다른 워커가 같은 row를 재claim하면 **두 워커가 같은 결제를 PG에 동시에 호출**하는 것이 재현됐다
(실측: `order1 PG 호출 횟수=2`). 당시에는 DB 상태(`Payment`, outbox)가 정합했기 때문에 `OutboxEvent.markProcessed()`만
멱등하게 고치고, PG 호출 중복은 멱등키(`"order-" + orderId`)에 맡기기로 했다.

이 ADR은 그 "맡기기로 한" 부분을 다시 본다. 코드를 읽어 확인한 현재 상태는 다음과 같다.

1. **멱등키를 실제로 쓰는 곳이 없다.** `PgChargeRequest`에 키가 실려 나가지만, 현재 PG 구현체인
   `LoggingPgPaymentGateway`(플레이스홀더)는 키를 로그로만 찍고 호출마다 새 `PG-<UUID>`를 발급한다.
   테스트용 `FakePgPaymentGateway`도 마찬가지로 호출 횟수만 세고 키를 보지 않는다.
2. 그래서 A2 상황에서 두 번째 응답도 **새 `pgTransactionId`로 성공**한다. `Payment.markSucceeded`가 `false`를
   반환(이미 `REQUESTED` 아님)해 `PaymentChargeExecutor.handleSuccess`가 `log.error`("정산/환불 상태와 불일치
   가능성")만 남긴다. 즉 현재 mock 기준으로는 **이중 승인이 실제로 일어나는 구조**이고, DB는 한 건만 `SUCCEEDED`로
   기록되므로 두 번째 승인은 시스템이 추적하지 못하는 청구로 남는다.
3. PG 호출은 금지 패턴(트랜잭션 안 외부 호출)을 피하려고 트랜잭션 밖에서 수행된다. 그래서 claim 이후에는
   outbox row 단위 lease만으로 소유권을 주장하고, **결제 단위로는 "누가 지금 이 결제를 호출 중인가"를 나타내는
   값이 없다.**
4. **PG 승인 성공 후 DB 반영 실패 시 재승인.** 동시 호출(A2)이 아니라 워커 한 명만으로도 이중 승인이 생긴다.
   1. PG 승인 성공(돈 나감)
   2. `markSucceeded`에서 DB 오류로 롤백 → 결제는 `REQUESTED`로 남음
   3. `PaymentChargeExecutor.handleSuccess`가 `DataAccessException`/`TransactionException`만 잡아
      `pgTransactionId`를 `log.error`로 남기고 **예외를 다시 던진다.** 예외는 `charge()`와 릴레이의 결제 루프를
      빠져나가므로, **같은 공구의 남은 결제는 이번 회차에 호출되지 않는다.**
   4. 릴레이의 `catch (RuntimeException)`이 `markPendingForRetry`로 row를 `PENDING`으로 되돌린다. `attemptCount`를
      소모하고 `BASE_BACKOFF × 2^attemptCount`(첫 재시도 20초, 최대 10분) 뒤로 예약한다. 소진(`MAX_ATTEMPTS`=11) 시
      이 경로는 결제 일괄 실패 처리 없이 "수동 확인 필요" 로그만 남긴다.
      - DB가 계속 죽어 있으면 `markPendingForRetry`도 실패한다. 이 경우 `runOnce`의 catch가 로그만 남기고 row는
        `PROCESSING`에 남아 `LEASE_TIMEOUT`(90분) 뒤 재claim으로 복구된다.
   5. 재시도 시 결제가 여전히 `REQUESTED`이므로 PG를 **다시 승인**

   이 경우 아래 1차 방어(선점)는 재승인을 lease만큼 **늦출 뿐 막지 못한다**(선점은 해제되지 않고 남지만, lease가
   끝나면 재선점 후 재호출). 막을 수 있는 것은 같은 키의 재요청에 첫 승인을 돌려주는 **멱등키(2차 방어)**나
   재호출 전 PG 조회뿐이다. 3의 `log.error`는 이중 승인을 막지 못하고, 추적 근거(`pgTransactionId`)만 남기는 임시 조치다.

## 비교 대상

| 구현 | 방식 | 비고 |
|---|---|---|
| A. 선점 없음 + 멱등키만 | 중복 호출은 허용하고 PG가 같은 키의 재요청을 흡수 | 구현 가장 단순. 실제 PG의 키 동작이 미검증이라 단독으로 의존하기엔 위험. 호출 중복 자체는 그대로 남음 |
| B. `PaymentStatus.CHARGING` 추가 | `REQUESTED → CHARGING → 결과`로 상태를 늘려 호출 중임을 상태로 표현 | `markSucceeded`/`markFailed`/`failRequestedByGoodsFundingId`/`findIdsByGoodsFundingIdAndStatus(REQUESTED)`/`loadForCharge`/웹훅(`applyWebhookResult`) 등 `REQUESTED`를 가정한 코드 전부에 영향. 크래시로 `CHARGING`에 남은 결제의 복구 정책도 필요 |
| C. `Payment`에 선점 시각(`charge_claimed_at`) + lease **(권장)** | 결제 행 락 아래서 선점 시각을 기록하고, lease 안이면 다른 워커가 호출하지 못하게 함. 상태 enum은 그대로 | 기존 `REQUESTED` 필터·웹훅·환불 경로 무영향. 크래시는 lease 만료로 자동 복구 |

C안은 호출 중복을 줄이고(1차 방어), 1차로 못 막는 중복은 A안의 멱등키가 흡수(2차 방어)하는 **두 겹 구조**다.
A는 단독안이 아니라 C의 2차 방어로 포함한다.

**구현 순서: 2차 방어(멱등키)를 먼저 구현한다.** 배경 4(PG 성공 후 DB 반영 실패)는 멱등키로만 해결되고, A2(동시 호출)도
멱등키가 있으면 호출은 2회지만 승인은 1회로 흡수된다. 즉 멱등키 하나로 두 시나리오의 **이중 승인**이 모두 막힌다.
선점(1차 방어)은 그 뒤에 **호출 횟수 자체**를 줄이는 최적화로 도입한다. 선점은 엔티티 컬럼·짧은 트랜잭션·
해제 규칙·`IN_FLIGHT` 처리까지 변경 범위가 크고, 멱등키 없이 먼저 넣으면 배경 4가 그대로 남는다.

| 단계 | 내용 | 막는 것 |
|---|---|---|
| 1단계 | mock PG 멱등키 재생 + Fake PG 요청 수/승인 수 분리 | 배경 4·A2의 **이중 승인** |
| 2단계 | `Payment` 선점(C안) | A2의 **중복 호출**(PG 부하·로그 노이즈) |

### 1차 방어 (C안) — 호출 소유권 선점

- **엔티티** (`payment/domain/Payment.java`): nullable `charge_claimed_at`(선점 시각)과 `charge_claim_token`(선점
  소유자 식별 토큰) 컬럼(스키마는 `ddl-auto=update`로 반영).
  `tryClaimForCharge(now, lease)`는 `status == REQUESTED`이고 (미선점 또는 `charge_claimed_at <= now - lease`)일 때만
  선점 시각을 기록하고, **선점마다 새로 만든 토큰**(UUID)을 저장해 돌려준다(실패 시 없음).
  `releaseChargeClaim(token)`은 **저장된 토큰이 인자와 같을 때만** 시각과 토큰을 비운다(compare-and-release, 아래
  "선점 해제 규칙" 참고). `markSucceeded`/`markFailed`의 `REQUESTED` 가드는 그대로 유지한다.
- **서비스** (`PaymentService`): 선점은 `findByIdForUpdate`(결제 행 락) 아래의 **짧은 트랜잭션**에서만 한다.
  기존 `loadForCharge`를 선점 포함 메서드로 교체하고 결과를 `이미 종결 / 다른 워커가 처리 중(IN_FLIGHT) / 선점 성공`
  으로 구분한다. PG 호출은 이 트랜잭션 밖에서 한다(금지 패턴 유지).
- **실행기** (`PaymentChargeExecutor`): 선점 실패(`IN_FLIGHT`)면 **PG를 호출하지 않고** `ChargeOutcome.IN_FLIGHT`를
  반환한다. 선점 성공 시 받은 토큰을 PG 호출이 끝날 때까지 들고 있다가, **결과가 확정된 경우에만** 그 토큰으로 선점을
  푼다(아래 "선점 해제 규칙"). `SUCCESS`/`FAILURE`는 `Payment.markSucceeded`/`markFailed`가 상태를 바꾸는 같은 트랜잭션에서 선점 값도 함께 비운다.
- **릴레이** (`PaymentFanOutRelayScheduler`): `IN_FLIGHT`가 하나라도 있으면 `attemptCount`를 소모하지 않는
  `markPendingRecheck`로 row를 `PENDING`으로 되돌리고, **결제 선점 lease 뒤**에 다시 보게 예약한다.
  - row를 건드리지 않고 건너뛰면 안 된다. 그러면 row가 이 워커 소유의 `PROCESSING`으로 남아 `LEASE_TIMEOUT`(90분)까지
    아무도 처리하지 못한다. 이는 f0d3252("릴레이 처리 중 예외 시 outbox가 PROCESSING에 갇히지 않도록 재시도 예약")에서
    없앤 **갇힘을 다시 만드는 것**이다.
  - 초기 초안이 `markPendingRecheck`를 피한 이유(이미 `PROCESSED`된 row에서 `IllegalStateException`)는 b174f3c 이후
    해소됐다. `markPendingRecheck`는 소유권(`claimedBy`)을 먼저 확인하고, 다른 워커가 재claim·완료한 row면 예외 없이
    `false`를 반환한다. 내가 소유한 row는 처리 중 항상 `PROCESSING`이므로 상태 가드에 걸리지 않는다.
  - 같은 회차에 `AWAITING_PG`와 `IN_FLIGHT`가 함께 있으면 더 짧은 간격(선점 lease)으로 예약한다. 재확인 때
    `AWAITING_PG` 결제는 다시 확인되고, `IN_FLIGHT` 결제는 선점이 남아 있으면 또 건너뛴다.
  - `attemptCount`를 소모하지 않으므로, 선점이 풀리지 않는 결제(예: 해제하지 않은 응답 불명 건)가 있으면 lease 간격으로
    무한히 재확인한다. 선점 자체가 lease로 만료되므로 무한 반복은 아니지만, 이 동작을 실험 6에서 확인한다.

### 선점 해제 규칙

**1. PG가 요청을 받지 않은 것이 확실할 때만 선점을 푼다.**

기준은 "결과를 아는가"가 아니라 "**PG에 요청이 도달하지 않았거나, PG가 처리하지 않았다고 명시했는가**"다.

| 상황 | PG가 요청을 처리했을 가능성 | 선점 |
|---|---|---|
| 연결 실패(connect refused 등) — 요청이 나가기 전 | 없음(확정) | 해제 |
| 요청 전송 전 우리 쪽 검증 실패 | 없음(확정) | 해제 |
| PG가 **"처리하지 않음"이라고 명시한 재시도 가능 오류** | 없음(PG가 명시) | 해제 |
| read timeout (요청은 나갔고 응답을 못 받음) | **있음 — 모름** | **해제하지 않음** |
| 원인을 분류하지 못한 예외 | **모름** | **해제하지 않음** |
| `AWAITING_PG`(`PENDING`) — PG가 접수했고 결과 대기 중 | **있음(접수됨)** | **해제하지 않음** |
| 명시적 `SUCCESS` / `FAILURE`(확정 종결) | 처리됨 | 종결 전이 시 같은 트랜잭션에서 **무조건 비움**(토큰 무관, 아래 참고) |

- **분류 못 한 경우의 기본값은 "해제하지 않음"이다.** 해제는 "미도달이 확실하다고 분류된 경우"에만 허용하는 허용 목록이다.
  새 예외 유형이 생겨도 기본이 안전한 쪽이다.
- 해제하지 않은 선점은 (a) lease가 끝날 때까지 기다리거나, (b) PG 조회 API로 실제 상태를 확인하는 경로로 넘긴다.
  (b)는 현재 `PgPaymentGateway`에 조회 메서드가 없어서(`charge`뿐) 인터페이스 확장이 필요하다 — 아래 "결정" 항목.
- 응답을 못 받은 상태에서 풀면 다음 워커가 곧바로 같은 결제를 다시 호출한다. 첫 호출이 실제로 처리됐다면 이중 청구이고
  막아주는 건 PG의 멱등키뿐이다. 즉 1차 방어가 가장 필요한 순간에 스스로 풀리게 된다.
- `AWAITING_PG`는 이 ADR에서 **"PG가 접수했고 결과 대기 중"**으로 정의한다(ADR-0006 축 1, 가상계좌 발급 후 입금 대기).
  접수된 요청에 같은 결제로 `charge`를 또 부르면 가상계좌 중복 발급이나 멱등키 재생 충돌(아래 참고 절)이 생기므로,
  재확인은 선점을 유지한 채 조회 경로 또는 웹훅으로 해야 한다. 입금 대기는 며칠이 걸릴 수 있어 lease 안에 끝나지 않는다.
  따라서 `AWAITING_PG`의 선점·재확인 방식은 아래 결정 항목에서 정한다.
- 비용: 해제하지 않은 결제의 재시도는 최소 lease만큼 늦어진다. 현재 코드는 예외를 `RETRY_NEEDED`로 보고 백오프(10초~) 뒤
  재호출하는데, 선점 유지는 이 하한을 lease 길이로 끌어올린다. 그래서 lease 길이가 더 중요한 결정값이 된다.
- **종결 전이에서의 비움은 소유권을 확인하지 않는다.** `markSucceeded`/`markFailed`가 결제 행 락 아래에서 상태를 바꿀 때
  선점 시각·토큰도 함께 무조건 비운다. 기능상 필수는 아니다(선점은 `REQUESTED`일 때만 걸리므로 종결 후엔 어차피 재선점 불가).
  그래도 비우는 이유: (a) 종결된 결제에 선점 값이 남으면 "선점한 채 멈춘 결제" 모니터링에 거짓 신호가 된다,
  (b) 같은 트랜잭션이라 추가 비용이 없다, (c) 엔티티 메서드 안에 두면 PG 호출 없이 상태가 바뀌는 웹훅 경로
  (`applyWebhookResult`, 토큰 없음)도 함께 처리된다. 토큰 비교(compare-and-release)는 결제가 `REQUESTED`로 남아 재시도를
  위해 푸는 경우에만 적용한다.
- 재시도할 때도 같은 멱등키(`"order-" + orderId`)로 호출한다.
- 구현 시 필요한 변경: 지금 `PaymentChargeExecutor`는 PG 호출 예외를 `RuntimeException` 하나로 잡아 `RETRY_NEEDED`로 돌린다.
  "요청 미도달 확정"을 나타내는 예외 유형(또는 결과 코드)을 게이트웨이 계약에 명시해야 위 표를 코드로 옮길 수 있다.

**2. 해제는 내 선점일 때만 한다(compare-and-release).**

해제를 결제 id만으로 하면 다음 순서에서 남의 선점을 지운다.
1. 워커1이 선점하고 PG 호출이 lease보다 오래 걸림
2. lease 만료 → 워커2가 선점하고 호출 시작
3. 워커1이 뒤늦게 끝나 해제 → **워커2의 선점이 지워짐**
4. 워커3이 선점해 호출 → 같은 결제의 세 번째 동시 호출

- 선점할 때 호출마다 새 토큰을 발급하고, 해제는 결제 행 락(`findByIdForUpdate`) 아래에서 **저장된 토큰이 같을 때만**
  한다. 토큰이 다르면(이미 다른 워커가 재선점) 아무것도 하지 않는다.
- 워커 ID가 아니라 호출마다의 토큰을 쓰는 이유: 같은 워커가 lease 만료 후 다시 선점하는 경우도 이전 호출과 구분해야 한다.
- 늦게 끝난 워커의 **결과 기록**(`markSucceeded`/`markFailed`)은 소유권과 무관하게 허용한다. 상태 가드(`REQUESTED`일 때만
  전이)와 멱등키가 이미 보호하기 때문이다. 소유권 확인이 필요한 것은 선점 해제뿐이다.
- lease 연장(하트비트)은 도입하지 않는다. lease를 PG 타임아웃보다 길게 잡는 것으로 갈음한다.

### 2차 방어 — 멱등키를 지키는 mock PG (1단계, 먼저 구현)

- `LoggingPgPaymentGateway`(main, 임시 mock PG)를 `idempotencyKey`별로 첫 **승인** 결과를 저장·재생하도록 바꾼다
  (`ConcurrentHashMap.computeIfAbsent`). 같은 키로 다시 호출되면 새로 승인하지 않고 저장된 `PgChargeResult`를 돌려준다.
- **재생 대상은 `SUCCESS`만으로 한정한다.** `PENDING`까지 재생하면 `AWAITING_PG` 재확인이 영원히 `PENDING`만 받고
  (아래 "PENDING 재확인과 멱등키 재생의 충돌"), `FAILURE`까지 재생하면 일시 실패 후 재시도가 영원히 실패한다.
  이미 승인된(돈이 나간) 결과만 재생하면 이중 승인은 막으면서 두 충돌을 피한다. 실제 PG의 키 동작은 이슈 #9에서 확인한다.
- **구현 주의 — `computeIfAbsent`는 매핑 함수가 돌려준 값을 그대로 저장한다.** "SUCCESS만 저장"하려면 매핑 함수가
  성공이 아닐 때 **`null`을 돌려줘야** 한다(`null`이면 저장하지 않는다). 그러면 `computeIfAbsent`의 반환값도 `null`이
  되므로, 이번 호출의 실제 결과(`PENDING`/`FAILURE`)는 매핑 함수 밖의 지역 변수로 따로 받아 호출자에게 돌려준다.

  ```java
  PgChargeResult[] fresh = new PgChargeResult[1];
  PgChargeResult stored = approvals.computeIfAbsent(request.idempotencyKey(), key -> {
      fresh[0] = approve(request);                       // 실제 승인 시도
      return fresh[0].status() == SUCCESS ? fresh[0] : null; // SUCCESS만 저장
  });
  return stored != null ? stored : fresh[0];             // 저장된 승인 재생 또는 이번 비성공 결과
  ```
  - 키가 이미 있으면 매핑 함수가 돌지 않으므로 `fresh[0]`은 `null`이고 `stored`가 반환된다.
  - 매핑 함수 안에서 같은 맵을 수정하지 않는다(`ConcurrentHashMap` 규약 위반).
- 1단계는 선점 없이 들어가므로, 동시 호출(A2)에서 두 요청이 같은 키로 **동시에** 도달하는 경우도 승인 1건이어야 한다.
  `computeIfAbsent`가 같은 키의 동시 호출을 직렬화하므로 mock 수준에서는 성립한다.
- **목적:** 크래시·타임아웃·재claim 때문에 같은 결제가 다시 호출돼도 **PG 승인은 한 번만** 일어나게 한다.
  멱등키를 도입하는 가장 큰 이유는 "PG는 승인했는데 DB 반영 전에 프로세스가 죽은 경우"다. 이 경우 재시작 후 결제는
  `REQUESTED`로 남아 있고, 같은 결제를 다시 호출할 수밖에 없다.
- **현재 mock의 보장 범위: 같은 프로세스 안의 재시도만.** mock은 인메모리라 위 크래시 예시는 **막지 못한다**(재시작하면
  기록이 사라진다). 실제 PG는 키 기록을 PG 서버에 보관하므로 이 한계는 mock에만 있다. 게다가 main mock은 항상 성공하고
  예외를 던지지 않으므로, 한 번 승인이 DB에 반영되면 다음 호출은 `loadForCharge`의 `alreadyTerminal()`에서 걸러져 PG까지
  오지 않는다. 같은 프로세스에서 **재생 경로를 실제로 타는 경우**는 다음뿐이다.
  - lease가 만료된 사이 다른 워커가 같은 결제를 재claim해 동시에 호출하는 경우(단일 인스턴스 A2)
  - `markSucceeded`가 **예외로 실패(롤백)**해 결제가 `REQUESTED`로 남은 뒤 재시도되는 경우(배경 4)
    (`markSucceeded`가 `false`를 반환한 경우는 이미 `REQUESTED`가 아니라는 뜻이므로, 다음 호출은 `alreadyTerminal()`에서
    걸러져 재생 경로를 타지 않는다.)

  이 두 경로는 Fake PG를 쓰는 통합 테스트(실험 2·4)로 재현해야 "검증했다"고 쓸 수 있다. 그 전에는 설계상 기대일 뿐이다.
- **이슈 #9(실제 PG 샌드박스)로 넘기는 검증 항목:**
  - 크래시 후 재시작 시 같은 키 재호출이 승인 1건으로 흡수되는지(PG 서버 쪽 키 보관)
  - 다중 인스턴스에서 서로 다른 인스턴스가 같은 키로 호출해도 승인 1건인지
  - 같은 키로 **금액이 다른** 요청이 오면 실제 PG가 어떻게 응답하는지(거절 / 첫 결과 재생 / 새 승인)
  - `FAILURE` 뒤 같은 키로 재시도하면 실패가 그대로 재생되는지 — mock의 "`SUCCESS`만 재생" 가정과 맞는지.
    결과에 따라 결정 항목의 "명시적 `FAILURE`일 때만 새 키" 규칙 도입 여부가 갈린다.
  - 키 유효기간, 재요청 응답 형식

## 실험 설계 (구현 후 실측 필요)

`PaymentFanOutRelayConcurrencyTest` 계열 통합 테스트(Testcontainers MySQL, `ExecutorService`)로 다음을 재현·실측한다.
테스트용 `FakePgPaymentGateway`는 같은 키 재생, **요청 수(`callCountFor`)와 실제 승인 수(`chargeCountFor`)의 분리**,
키 무시 대조군 토글(`ignoreIdempotencyKey`)을 갖추게 한다.

1. **A2 재실행**: 선점 도입 후 같은 흐름에서 PG 요청이 2회에서 1회로 줄고(두 번째 워커는 `IN_FLIGHT`), 두 워커 모두
   예외 없이 끝나며 `Payment=SUCCEEDED`인가.
2. **A9 (2차 방어 단독)**: 선점 lease를 0으로 주입해 두 워커가 모두 PG에 도달해도 실제 승인 수가 1이고, 두 응답의
   `pgTransactionId`가 같으며 DB 값과 일치하는가.
3. **A9 대조군**: 키 무시 + 선점 우회면 승인이 2(이중 승인 재현), 키 무시 + 선점 on이면 1인가. 같은 코드가 설정에 따라
   결과가 갈려야 이 방어들이 실제로 효과가 있다고 말할 수 있다.
4. **A8 — PG 성공 후 DB 반영 실패 재시도(배경 4, 1단계 핵심 실험, 실측 완료)**: `markSucceeded`에 DB 예외를 1회 주입한다.
   - 1단계(멱등키만): 재시도에서 PG 요청 수 2, 실제 승인 수 1, 두 응답의 `pgTransactionId`가 같고 최종 `SUCCEEDED`인가.
   - 대조군(키 무시): 같은 흐름에서 승인 수 2(이중 승인 재현).
   - 2단계(선점 추가 후): lease 안의 재시도는 `IN_FLIGHT`로 PG 요청이 늘지 않고, lease 이후 재시도는 요청 2·승인 1인가.
5. **선점 경합**: N 스레드가 같은 결제를 동시에 선점 시도하면 정확히 1명만 성공하는가.
6. **응답 불명 시 재호출 방지**: PG 호출이 예외(타임아웃)로 끝난 직후 다른 워커가 같은 결제를 곧바로 선점해 호출하지
   못하는가(선점이 lease 만료까지 유지되는가). lease가 지난 뒤에는 같은 키로 재호출되는가.
7. **해제 허용 목록**: 연결 실패·전송 전 검증 실패·PG가 "처리 안 함"을 명시한 오류에서만 선점이 풀리고, read timeout·
   분류 못 한 예외·`AWAITING_PG`에서는 풀리지 않는가(Fake PG에 미도달 예외/read timeout/접수 후 대기 응답을 주입).
8. **늦게 끝난 워커의 해제**: 선점이 만료돼 워커2가 재선점한 뒤 워커1이 뒤늦게 끝나 해제를 시도해도 워커2의 선점이
   유지되고(토큰 불일치), 워커3의 선점 시도가 `IN_FLIGHT`로 거절되는가. 토큰 없이 해제하는 대조군에서는 워커3이
   통과함을 재현한다.
9. **불변식(jqwik, 필요 시)**: "한 결제의 `SUCCEEDED` 전이는 최대 1번이다", "종결 후 상태는 되돌아가지 않는다",
   "선점은 동시에 한 토큰만 유효하다"를 무작위 커맨드 시퀀스(선점/성공/실패/해제/lease 만료)로 검증한다. 재현된 반례는
   example-based 회귀 테스트로도 고정한다.

기존 A1·A3~A6·B1이 회귀 없이 통과하는지도 확인한다. 재현 여부와 무관하게 모든 시나리오를
`docs/experiments/adversarial-test-log-payment.md`에 기록한다.

## 결정 (초안)

- **구현 순서: 멱등키(1단계) → 선점(2단계).** 1단계에서 실험 2·3·4를 먼저 실측하고, 2단계에서 실험 1·5~9를 실측한다.
  1단계 결과(배경 4와 A2의 승인 수가 1)가 확인되면 2단계 도입 여부와 시기를 다시 판단한다.
- **C + 멱등키 mock(두 겹).** 위 비교에서 기존 `REQUESTED` 기반 코드·웹훅·환불 경로를 건드리지 않고
  크래시 복구가 lease 만료로 자동 처리되는 점이 B보다 낫다고 본다. 다만 이 판단은 코드를 읽고 한 것이며
  실측으로 확인되기 전에는 결론이 아니다.
- **사람이 정해야 할 값**
  - 결제 선점 lease 길이: PG 호출 타임아웃보다 길고 outbox `LEASE_TIMEOUT`(90분)보다 짧아야 한다.
    PG 타임아웃 값 자체가 아직 정해져 있지 않아 같이 정해야 한다. 응답을 못 받은 결제는 lease 만료까지 재시도가
    막히므로(선점 해제 규칙 1), 길수록 이중 호출 위험은 줄고 재시도 지연은 는다.
  - `AWAITING_PG` 결제의 선점과 재확인 방식: 선점을 유지한 채 (a) 조회 API(`PgPaymentGateway`에 조회 메서드 추가)로
    재확인할지, (b) 웹훅만 믿고 재확인 호출을 두지 않을지, (c) 기존처럼 `charge`를 같은 키로 재호출할지.
    mock이 `SUCCESS`만 재생하므로 (c)도 mock과 충돌하지는 않지만, 실제 PG에서 접수된 요청을 같은 키로 다시
    `charge`할 때의 동작(가상계좌 중복 발급 등)은 이슈 #9에서 확인해야 한다. 입금 대기가 lease를 넘길 수 있다는 점도 함께 정해야 한다.
  - 응답을 못 받아 해제하지 않은 결제를 lease 만료만 기다릴지, PG 조회 API로 실제 상태를 확인해 넘길지.
  - `IN_FLIGHT` 처리는 (b) `markPendingRecheck`로 선점 lease 뒤 재확인 예약으로 정했다(위 "릴레이" 항목).
    (a) 건너뛰기는 outbox row를 90분간 `PROCESSING`에 가두므로 기각한다. 소유권 가드는 b174f3c로 이미 있다.
  - `markSucceeded`가 `false`일 때 저장된 `pgTransactionId`와 다르면 이중 승인으로 탐지·환불할지:
    이 ADR 범위에는 넣지 않았고, ADR-0005 환불 경로와 연계해 후속으로 다룬다.
- **멱등키 단위: 시도(attempt) 기준 키는 쓰지 않는다(확정).** 재시도마다 키가 바뀌면 배경 4(PG 성공 후 DB 반영 실패 →
  재시도)에서 PG가 재시도를 새 요청으로 보고 다시 승인한다. 이중 승인을 막으려면 **승인 여부를 모르는 재시도는 반드시
  같은 키**로 보내야 하므로, 시도 기준 키는 이 ADR의 목적과 정반대다.
  - 현재 키(`"order-" + orderId`)는 유지한다. `uk_payment_order_id` 유니크 제약으로 주문당 결제가 1건이라 주문 기준과
    결제 기준이 사실상 같다.
  - 같은 주문에 결제가 새로 생기는 흐름(재결제, 환불 후 재시도 등)이 도입되면 `paymentId` 기준으로 바꾼다
    (ADR-0005 "환불 요청에도 키를 적용할지" 항목과 함께 결정).
- **명시적 `FAILURE` 뒤 재시도의 키 규칙: 보류(실제 PG 문서 확인 후 결정, 이슈 #9).**
  - mock이 `SUCCESS`만 재생하는 것은 "PG가 실패 결과는 재생하지 않는다"는 **가정**이다. 실제 PG가 같은 키의 실패 응답도
    재생한다면, 일시 실패라도 재시도(`MAX_ATTEMPTS`=11)가 모두 같은 실패를 받아 결제가 `FAILED`로 확정된다.
  - 그 경우의 규칙 후보: **명시적 `FAILURE`일 때만 새 키를 발급한다**(예: `payment-{paymentId}-{failureSeq}`).
    명시적 실패는 승인되지 않은 것이 확실하므로 새 키로 재시도해도 이중 승인이 없다. read timeout·분류 못 한 예외·
    `PENDING`처럼 **승인 여부를 모르는 경우는 같은 키를 유지**한다(선점 해제 규칙 1과 같은 기준: 모르면 안전한 쪽).
  - 이 규칙은 `failureSeq`를 결제에 저장해야 하므로(엔티티 컬럼 추가) PG 동작 확인 전에는 구현하지 않는다.
    1단계 구현(현재 키 유지, `SUCCESS`만 재생)은 이 결정과 무관하게 진행한다.

## 트레이드오프

*(구현·실측 후 채움.)*

알려진 것(코드로 확인된 사실)만 적어 둔다.
- 결제당 컬럼 둘(선점 시각, 토큰)이 추가되고, 결제 선점과 해제에 짧은 트랜잭션과 결제 행 락이 한 번씩 더 든다. 참여 트랜잭션(ADR-0001)이
  아니라 릴레이 경로라 마감 직전 참여 경합에는 영향이 없다고 본다(가설 — 실측 전).
- 선점은 호출 중복을 줄일 뿐 없애지 못한다. PG 호출 직후·DB 반영 전 크래시 구간의 at-least-once는 남고,
  그래서 2차(멱등키)가 필수다.

## 참고 — 향후 재검토가 필요한 하위 질문

- 실제 PG 연동 시(이슈 #9) 2차 방어 절의 "이슈 #9로 넘기는 검증 항목"을 샌드박스로 검증한다. 결과에 따라 키 설계(`"order-" + orderId` 고정)가 환불·재결제 시 충돌하지 않는지도 함께 본다(ADR-0005의
  "환불 요청에도 키를 적용할지" 항목과 연결).
- **PENDING 재확인과 멱등키 재생의 충돌 가능성**: 릴레이가 `AWAITING_PG` 결제를 30분 뒤 `charge`로 다시 부르는 구조에서,
  mock PG가 같은 키에 첫 결과(`PENDING`)를 계속 재생하면 입금이 확인돼도 재확인이 영원히 `PENDING`만 받는다.
  재확인을 `charge` 재호출이 아니라 조회 API나 웹훅으로 할지는 ADR-0006(축 4) 영역이며, 구현 전에 이 ADR과 함께
  정리해야 한다. mock 쪽은 `SUCCESS`만 재생하기로 해서(2차 방어 절) 이 충돌을 피한다. 남은 질문은 실제 PG 동작이다.
- `Payment.chargeClaimedAt`이 있으면 "선점한 채 오래 멈춘 결제"를 모니터링 지표로 볼 수 있는지.

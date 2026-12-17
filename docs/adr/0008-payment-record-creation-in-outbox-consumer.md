# ADR 0008: Payment 레코드 생성을 참여 트랜잭션에서 outbox 컨슈머(릴레이)로 이전

- 상태: 결정됨 (2026-12-08 사용자 확정·구현, 2026-12-14까지 보완)
- 작성일: 2026-12-07
- 관련 이슈: #19
- 관련 ADR: [0001](./0001-concurrency-control-strategy.md), [0003](./0003-payment-timing-strategy.md),
  [0004](./0004-payment-fanout-trigger-strategy.md), [0005](./0005-partial-fanout-failure-refund-strategy.md),
  [0007](./0007-payment-charge-claim-and-idempotency.md)

## 배경

아래 "배경"은 **변경 전** 구조를 기준으로 한다.

ADR-0003(목표 달성 후 결제)과 ADR-0004(outbox 폴링 릴레이)에 따라, 목표 수량을 채우는 **마지막 참여 요청**의
트랜잭션(`OrderService.participateGoodsFunding`, `READ_COMMITTED`)은 다음을 모두 수행한다.

1. 공구 row 비관적 락 획득 → `FINISHED` 전이 + 마지막 주문 저장
2. 공구의 **전체 주문 N건 조회** (`findAllByGoodsFundingId`)
3. **Payment N건 INSERT** (`PaymentService.createRequestedPaymentsForFunding`, 상태 `REQUESTED`)
4. outbox 이벤트 1건 INSERT (`recordPaymentFanOutRequested`)

변경 전 릴레이(`PaymentFanOutRelayScheduler`)는 outbox를 claim한 뒤 **이미 존재하는** REQUESTED Payment를 조회해
PG를 호출할 뿐, Payment 행은 만들지 않는다.

### 문제

- 2·3번은 N(= 목표 수량 이하의 주문 수)에 비례한다. 이 비용이 마지막 참여자 **한 명의 응답 시간**에 얹힌다.
- 그 요청이 공구 row 락을 쥔 채 이 작업을 하므로, 그 시간 동안 같은 공구로 들어오는 다른 요청도 대기한다.
- 반면 4번(outbox 1건)은 상수 비용이고, 1번과 4번은 "상태 확정과 후속 작업 필요 사실의 기록을 원자적으로 묶는다"는
  outbox 패턴의 본질이라 같은 트랜잭션에 있어야 한다. **2·3번은 그 원자성에 필수가 아니다.**
  outbox 행만 있으면 Payment 생성은 나중에 해도 유실되지 않는다.
- 일반적인 outbox 결제 구조는 Payment 레코드를 컨슈머에서 만든다. 변경 전 구조는 이 점에서 달랐다.

> 이 ADR은 "마지막 참여자 부담"만 다룬다. PG 대기 건을 재승인 대신 상태 조회로 확인하는 문제(중복 호출 우려)는
> 참여 요청 지연과 무관한 정합성 문제이므로 ADR-0007과 후속 ADR에서 별도로 다룬다.

## 설계

**Payment 생성을 outbox 릴레이로 옮긴다.** 별도 대안 비교는 하지 않는다. 구조(outbox + 폴링 릴레이)는 ADR-0004에서
이미 확정됐고, 참여 커밋 후 이벤트(`AFTER_COMMIT`)로 생성하는 방식은 ADR-0004가 제외한 dual-write 구멍 때문에 후보가 아니다.
변경 전 방식(참여 트랜잭션에서 생성)은 대안이 아니라 아래 실험의 **측정 기준선**이다.

**참여 트랜잭션** (`OrderService.participateGoodsFunding`)
- `FINISHED` 전이 시 `outboxEventService.recordPaymentFanOutRequested`만 호출한다. 주문 조회·Payment 생성 제거.
- `OrderService`가 `PaymentService`에 의존하지 않게 된다(클래스 기준). 단 `OrderService`는 여전히 `OutboxEventService`(payment 패키지)에 의존하고, 릴레이가 새로 `OrderService`에 의존하므로 **패키지 기준으로는 `orders` ↔ `payment` 양방향 의존이 남는다.**

**릴레이** (`PaymentFanOutRelayScheduler.processOne`)
```
tryClaim → Payment 멱등 생성 → findRequestedPaymentIds → charge 루프 → 결과별 outbox 전이
```
- 주문 정보는 `OrderService.findFundingOrders`, 공구 가격은 `GoodsFundingService.getPrice`로 가져온다(서비스 간 Repository
  직접 접근 금지 규칙).
- Payment 생성은 `PaymentService.createRequestedPaymentsForFunding` **한 번의 `@Transactional` 호출**(N건을 한 트랜잭션)로
  수행한다. 릴레이 클래스 전체에는 트랜잭션을 걸지 않는다(PG 호출 구간은 트랜잭션 밖).

**멱등 생성** (릴레이 재시도·lease 만료 후 재claim 시 중복 생성 방지)
- `uk_payment_order_id` unique 제약이 최종 방어선이다.
- 릴레이는 해당 공구의 Payment가 하나라도 있으면(`hasPaymentsForFunding`) 생성 단계를 건너뛴다. 생성이 한 트랜잭션이라
  일부만 만들어진 상태는 남지 않으며, 재시도·재확인 회차마다 주문을 다시 조회하지 않기 위해서다.
- 생성 메서드 안에서도 기존 `order_id`를 조회해 없는 주문만 INSERT한다.
- 두 워커가 동시에 생성하면 한쪽은 unique 위반으로 트랜잭션이 롤백되고, 아래 "실패 처리"로 재시도를 예약한다.
  다음 시도에서는 생성을 건너뛴다. 정상 경합 한 번에도 `attemptCount`를 하나 소모하지만 드물어 감수한다.

**실패 처리 (예외 경로)**
- `processOne`은 claim 이후의 생성·조회·charge·outbox 전이 전체에서 **`RuntimeException`**을 잡아
  `markPendingForRetry`(지수 백오프, `MAX_ATTEMPTS` 11회)로 보낸다. 오류 메시지는 `예상치 못한 오류: {예외 클래스명}`이다.
  - 초안은 `DataAccessException`만 잡으려 했으나, 잡지 않은 예외가 나면 outbox가 `PROCESSING`인 채로 lease 만료(90분)까지
    남으므로 범위를 넓혔다.
  - 대신 `GoodsException`처럼 재시도해도 풀리지 않는 오류도 소진될 때까지 재시도한다.
- 다른 워커가 이미 소유한 이벤트면 `markPendingForRetry`가 `NOT_OWNER`를 반환하고 INFO 로그만 남긴다.
- **재시도 소진**: 예외 경로에서 소진되면 `log.error`만 남기고 Payment 상태는 바꾸지 않는다. 생성 단계에서 소진되면
  공구는 `FINISHED`인데 Payment가 0건이고, charge 단계에서 소진되면 `REQUESTED` Payment가 남는다. (결정 1번)
  예외 없이 "일부 결제 미완료"로 소진되는 경우에만 남은 `REQUESTED`를 `FAILED`로 바꾼다.

## 트레이드오프

- 얻는 것: 마지막 참여자의 응답·락 점유가 일반 참여자와 같은 상수 비용이 된다(아래 실험 1). `OrderService → PaymentService` 클래스 의존이 사라진다(패키지 간 양방향 의존은 남음).
- 잃는 것: `FINISHED`와 Payment 존재의 **원자성**(outbox가 "생성 예정"을 보증), 결제 가시화가 릴레이 주기(기본 1분)만큼 지연, 릴레이에 멱등 생성 책임 추가, 실패 모드가 "참여 전체 롤백"에서 "`FINISHED` 확정 후 생성 재시도"로 변경.

## 실험 결과

| # | 확인 항목 | 상태 |
|---|---|---|
| 1 | 마지막 참여 응답 시간 | **측정함.** N=500 median 633.3ms → 12.6ms (변경 전·후 1회씩 실행, 각 5회 반복, 로컬 Docker). N=10→500에서 변경 전은 37→633ms로 증가, 변경 후는 약 13ms. 공구 락 점유 시간은 응답 시간을 상한으로만 봤다. 조건은 [테스트 로그](../experiments/adversarial-test-log-payment.md) |
| 2 | 반복 실행에도 Payment가 N건 | **부분 확인.** `C1` 테스트가 있으나, 두 번째 실행 시점에는 outbox가 이미 `PROCESSED`라 생성 건너뛰기 경로는 타지 않는다 |
| 3 | 생성 실패 시 0건, 재시도 예약, 다음 실행에서 N건 | `C2` 테스트(다른 공구 소속 Payment를 미리 넣어 unique 위반 유발). 생성 커밋 후 charge 전 크래시 후 재claim하는 경우의 전용 테스트는 없다 |
| 4 | 두 워커의 동시 생성 경합 | **미실시.** `A2`는 lease 재claim 시 PG 중복 호출을 다루며, 동시 생성(unique 위반)은 재현하지 않는다 |
| 5 | Payment 불변식(jqwik) | **미실시** |

실제 PG 연동 전이라 모든 결과는 대체 구현 기준이다. 릴레이 쪽 생성 시간은 측정하지 않았다.

## 확정된 제약

- **금액 산정**: 변경 전에는 `FINISHED` 시점에 `주문 수량 × goodsFunding.getPrice()`로 계산했다.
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
3. **릴레이 cron**: 기본 1분을 유지한다. 변경 전에도 결제는 다음 릴레이 실행에서 시작됐고, 변경 후에도 같은 실행에서 생성과
   결제가 이어지므로 결제 시작 시점은 늦어지지 않는다. 달라지는 것은 Payment 행의 가시화 시점과 한 번의 실행 시간이다.
   값은 `goodsup.payment.fanout-relay.cron` 설정으로 조정할 수 있다.

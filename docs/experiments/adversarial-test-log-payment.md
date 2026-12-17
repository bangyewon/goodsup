# 적대적 동시성 테스트 로그 — 결제 fan-out (이슈 #9)

[인덱스로 돌아가기](./adversarial-test-log.md)

## 발견 기록

대상 로직: `PaymentFanOutRelayScheduler`/`OutboxEventService`의 claim/lease(ADR-0004 A안: Outbox + 폴링 릴레이, 이슈 #9)와,
Payment 생성을 참여 트랜잭션에서 릴레이로 옮긴 변경(이슈 #19, ADR-0008). 이 파일에는 **A2(lease 재claim 경합)** 와
**마지막 참여자 응답시간 측정**만 남긴다.

| # | 시나리오 | 실제 재현 여부 | 원인 | 수정 내용 | 관련 커밋 |
|---|---|---|---|---|---|
| A2 | lease(`LEASE_TIMEOUT`) 초과로 다른 워커가 같은 outbox row를 재claim하면, 원래 워커와 새 워커가 동시에 같은 결제를 PG에 중복 호출하고, 뒤늦게 완료 처리하려는 워커가 예외를 던질 수 있다 | **재현됨** | PG 호출은 트랜잭션 밖에서 수행되므로(금지 패턴 회피) claim 이후엔 lease만으로 소유권을 주장한다 — 두 워커가 동시에 `chargeOne`을 호출하면 PG 호출 자체가 중복되고(실측: `order1 PG 호출 횟수=2`), 뒤늦은 워커가 이미 `PROCESSED`인 row에 `OutboxEvent.markProcessed()`를 호출하며 `IllegalStateException`이 `runOnce`의 `DataAccessException` catch를 뚫고 전파됨(실측 로그: `worker1Failure=java.lang.IllegalStateException: PROCESSING 상태에서만 완료 처리할 수 있습니다`) | `OutboxEvent.markProcessed()`가 이미 `PROCESSED`면 예외 대신 조용히 흡수하도록 변경(`Payment.markSucceeded/markFailed`와 같은 방식). PG 이중 호출 자체(외부 호출 레벨의 at-least-once)는 idempotency key(`"order-" + orderId`)에 의존하는 기존 설계를 그대로 유지 — DB 상태(Payment)는 두 경우 모두 정합했다 | 이번 커밋(OutboxEvent/PaymentFanOutRelayConcurrencyTest) |
| A2-테스트환경 | (테스트 환경 자체의 결함) A2를 처음 작성했을 때 "재claim한 워커(worker-2)" 호출을 메인 스레드에서 동기로 실행하고, 블록을 푸는 코드(`order1Release.countDown()`)를 그 다음 줄에 둠 — worker-2도 worker-1과 같은 블록 지점(order1)에서 멈추므로, 블록을 풀어야 할 메인 스레드 자신이 먼저 블록돼버려 전체가 데드락됨(jstack으로 확인: 32분 경과, 워커 CPU 시간 0.02초 미만) | **재현됨** | "블록을 거는 지점"과 "그 블록을 푸는 지점"이 같은 실행 흐름(메인 스레드) 안에 있어, 자기 자신이 필요로 하는 release를 실행할 수 없는 자기 참조 데드락이었다 | 두 워커 모두 `ExecutorService`의 백그라운드 스레드로 제출하고, `worker1Started`/`worker2Started` 두 개의 개별 래치로 "둘 다 블록에 진입했음"을 확인한 뒤에야 메인 스레드에서 release하도록 재작성 | 이번 커밋(PaymentFanOutRelayConcurrencyTest) |

## 회고 (A2)

- **분석만으로는 예측하지 못한 부분**: PG 중복 호출은 idempotency key로 감수하기로 한 리스크였다. 실제로 재현해 보니
  진짜 문제는 그 뒤였다. 두 워커가 모두 자기가 완료 처리를 해야 한다고 보고 `markProcessed`를 호출하다가 미처리 예외가 났다.
  스레드를 블록시켜 재현한 뒤에야 알았다.
- **테스트 쪽에서 나온 문제**: A2 재현 테스트 자체에 데드락이 있었다. 블록을 거는 쪽과 푸는 쪽이 같은 메인 스레드에
  있었기 때문이다. 이후 지연 재현 테스트는 두 쪽을 서로 다른 스레드에 둔다.
- **아직 모르는 것**: PG 중복 호출은 idempotency key에 맡겼고, 실제 PG 연동 전까지는 검증하지 못했다
  (ADR-0004 "참고 — 향후 실측이 필요한 하위 질문" 참고).

## Payment 생성 위치 이전 — 마지막 참여자 응답시간 실측 (#19, ADR-0008 실험 1)

`LastParticipantLatencyExperimentTest`(`LATENCY_EXPERIMENT=true`일 때만 실행). 목표 수량 N의 공구에서 N-1명을
순차 참여시킨 뒤 **마지막 1건의 `participateGoodsFunding` 응답 시간**을 잰다(공구 락을 쥔 채 실행되므로 락 점유 시간의
상한이기도 하다). 같은 테스트를 변경 전 커밋(`a7c4ce0`, 참여 트랜잭션에서 주문 조회 + Payment 생성)과 변경 후(`2f83c5c`)에서
각각 실행했다. 측정 조건은 아래 "측정 환경"에 적었다.

### 측정 환경

| 항목 | 값 |
|---|---|
| 하드웨어 | Apple M1(8코어), 메모리 8GB, macOS 26.5.2 (노트북에서 IDE·Docker 등 다른 프로세스가 같이 떠 있었고 통제하지 않았다) |
| Docker | Docker Engine 29.6.1, VM 자원 8 CPU / 약 4GB 메모리(`docker info` 기준) |
| DB | Testcontainers 싱글턴 `mysql:8.0` 컨테이너(패치 버전은 기록하지 않음), 서버 설정 튜닝 없음(기본값), 앱↔DB는 Docker 포트 매핑을 통한 로컬 연결 |
| JVM / 프레임워크 | OpenJDK 26.0.1, Spring Boot 4.1.0, Spring Data JPA(Hibernate), MySQL Connector/J, Testcontainers 1.20.4 |
| 커넥션 풀 | Spring Boot 기본 HikariCP(설정 파일에 별도 지정 없음) |
| 스키마 | `spring.jpa.hibernate.ddl-auto=update`로 빈 컨테이너에 생성. 인덱스·제약은 엔티티 정의 그대로(`uk_payment_order_id` 등) |
| 트랜잭션 | `participateGoodsFunding`은 `READ_COMMITTED`, 공구 row `PESSIMISTIC_WRITE` 락(ADR-0001) |
| **SQL 로깅** | **`spring.jpa.show-sql=true`, `format_sql=true`가 켜진 상태로 측정**(`application.properties`가 테스트에도 적용됨). 모든 SQL이 표준출력으로 나가므로 문장 수가 많은 변경 전 경로(Payment N건 INSERT)의 시간에 로깅 비용이 포함되어 있을 수 있다. 끈 상태로는 측정하지 않았다 |
| 변경 전 코드 | 커밋 `a7c4ce0`을 별도 worktree로 체크아웃(참여 트랜잭션에서 `findAllByGoodsFundingId` + Payment N건 `save` + outbox 기록). 이 worktree는 gitignore 대상인 `application.properties`를 현재 저장소에서 복사해 사용 |
| 변경 후 코드 | 커밋 `2f83c5c`의 메인 코드(참여 트랜잭션은 outbox 1건만 기록, Payment는 릴레이가 생성). 측정 테스트 파일은 두 쪽에 동일한 사본 |
| 측정 구간 | `System.nanoTime()`으로 `OrderService.participateGoodsFunding` 호출 한 번 전후를 쟀다. 프록시, 트랜잭션 시작·커밋, DB 왕복이 포함되고 HTTP·컨트롤러·직렬화는 제외 |
| 시나리오 | 공구 1건당 목표 수량 N, 1인당 최대 1개, 가격 1000, 결제수단 CARD. 서로 다른 N명의 유저가 **순차**로 참여(동시성 없음). N-1번째까지는 일반 참여, N번째가 마지막(= `FINISHED` 전이) |
| 반복 | 워밍업 1회(N=10, 결과 버림) 후 N∈{10,100,500}마다 5회. 매 시도 사이에 공구·주문·Payment·outbox·알림 데이터를 모두 삭제해 테이블 크기를 N 이하로 유지. 유저 500명은 전체 측정 동안 재사용 |
| 집계 | "마지막 참여"는 5회 값의 median/min/max. "그 외 참여 평균"은 시도마다 앞선 N-1건의 평균을 구한 뒤 5회 평균 |
| 실행 방법 | `LATENCY_EXPERIMENT=true ./gradlew test --tests '*LastParticipantLatencyExperimentTest' -i` (변경 전·후 각각 한 번씩, 변경 전을 먼저 실행) |

**재현성 참고**: 같은 조건을 반복한 것이 아니라 변경 전·후를 한 번씩만 돌린 결과다. 앞서 마감 시각 문제로 실패하거나 조건이 달랐던 실행들의 값은
위 표에 쓰지 않았다. 그 실행들에서 N=10의 마지막 참여 median이 변경 전 102ms(실패한 실행), 변경 후 51ms로 위 표(37ms, 13.6ms)보다 컸다.
N이 작을 때는 JIT·커넥션 워밍업과 환경 잡음의 영향이 커서 **N=10의 절대값과 변경 전후 차이는 N=100, 500보다 신뢰도가 낮다.**
N=100, 500에서 변경 후 값이 12~16ms로 일관된 것은 여러 실행에서 공통이었다.

| N | 변경 전 마지막 참여 ms (median / min / max) | 변경 후 마지막 참여 ms (median / min / max) | 그 외 참여 평균 ms (전 → 후) |
|---|---|---|---|
| 10 | 37.3 / 28.7 / 70.0 | 13.6 / 12.9 / 27.9 | 19.3 → 16.4 |
| 100 | 265.9 / 100.3 / 438.6 | 13.9 / 9.8 / 62.5 | 19.5 → 18.9 |
| 500 | 633.3 / 274.4 / 1108.9 | 12.6 / 5.6 / 28.1 | 16.2 → 14.1 |

**관찰**
- 변경 전에는 마지막 참여 응답이 N에 비례해 늘었다(N=10→500에서 median 37→633ms). 변경 후에는 N과 무관하게 약 13ms로 일반
  참여(14~19ms)와 같은 수준이다. 가설("변경 전은 N에 비례, 변경 후는 평탄")과 일치했다.
- 그 외 참여의 평균은 변경 전후가 비슷했다(요청 경로가 같다).

**해석 시 주의**
- 비용이 사라진 것이 아니라 **릴레이로 옮겨졌다.** 이번에는 릴레이 쪽 실행 시간(Payment N건 생성 시간)을 측정하지 않았다.
- 순차 실행이라 "마지막 참여자가 락을 오래 쥐어 다른 요청이 대기하는 영향"(동시 요청의 대기 시간)은 직접 측정하지 않았고,
  락 점유 시간의 상한만 본 것이다.
- 로컬 Docker + fake 환경의 상대 비교이며 절대값은 프로덕션 근거가 아니다. 각 N당 5회라 min/max 편차가 크다(예: N=500 변경 전 274~1109ms).
- 측정 중 마감 임박 알림 스케줄러가 끼어들어 정리 단계가 FK 위반으로 실패한 적이 있어(마감 30분 설정), 마감을 30일 뒤로 바꾸고
  알림도 정리하도록 고친 뒤 다시 측정한 결과만 위에 기록했다.

## 멱등키 보완 1단계 실측 (#19, ADR-0007 실험 4·A2 재실행)

대상: `LoggingPgPaymentGateway`(main mock)와 `FakePgPaymentGateway`(테스트)가 멱등키별 첫 승인을 재생하도록 바꾼 변경(SUCCESS만 재생),
`PaymentChargeExecutor.handleSuccess`의 재생 승인 판정(`Payment.isSucceededWith`). 선점(2단계)은 아직 없다.
`FakePgPaymentGateway`는 **요청 수(`callCountFor`)와 실제 승인 수(`chargeCountFor`)를 분리**해 센다.

| # | 시나리오 | 가설 | 실측 결과 |
|---|---|---|---|
| A2 재실행 | lease 만료로 두 워커가 같은 결제를 동시에 PG에 호출 | 요청 2, 승인 1(두 번째는 같은 키로 재생) | **가설대로.** 요청 2 / 승인 1, 두 워커 모두 예외 없이 종료, 두 결제 `SUCCEEDED`(기존 단언 유지) |
| A8 | PG 승인 직후 `markSucceeded`에 DB 예외를 1회 주입 → outbox 재시도 | 재시도에서 요청 2, 승인 1, 같은 `pgTransactionId`로 `SUCCEEDED` | **가설대로.** 1회차 후 결제 `REQUESTED` + outbox `PENDING`, 재시도 후 `PROCESSED`. 요청 수=2, 승인 수=1, 두 `markSucceeded` 호출의 `pgTransactionId`가 같고 DB 값과 일치 |
| A8 대조군 | 같은 흐름에서 Fake가 멱등키를 무시 | 승인 2(이중 승인 재현) | **재현됨.** 요청 수=2, 승인 수=2 |

**관찰**
- 같은 테스트 흐름이 Fake의 키 처리 여부만으로 승인 1건 / 2건으로 갈렸다. 이 방어가 실제로 효과가 있다는 근거는 이 대조다.
- 기존 A1~A7, B1, C1, C2를 포함한 `PaymentFanOutRelayConcurrencyTest` 11건이 모두 통과했다(회귀 없음).
- `PaymentService`에 `@MockitoSpyBean`을 걸고 `doThrow(...).doCallRealMethod()`로 DB 오류를 1회 주입하는 방식은 의도대로 동작했다
  (스파이가 `@Transactional` 프록시 위에서도 실제 메서드를 정상 호출).

**해석 시 주의**
- 검증된 범위는 **같은 프로세스 안의 재시도**뿐이다. mock/Fake의 키 기록이 인메모리라 프로세스 크래시 후 재시작, 다중 인스턴스는
  검증하지 못했다(ADR-0007 "이슈 #9로 넘기는 검증 항목").
- Fake의 "SUCCESS만 재생" 규칙은 우리 가정이며 실제 PG의 실패 응답 재생 여부는 확인하지 않았다.
- A2 재실행에서 worker2는 재생된 승인으로 `markSucceeded`가 `false`를 받는다. 재생 판정(`isSucceededWith`) 로그 분류가 이 경로에서
  `info`로 나가는지는 로그 단언으로 확인하지 않았다.

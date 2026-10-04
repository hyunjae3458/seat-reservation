# 공연 좌석 예약 API

동일 좌석의 중복 판매와 다중 좌석의 부분 선점을 방지하는 Java/Spring Boot API입니다. 여러 서버가 공유하는 PostgreSQL에 선점·판매 상태와 요청·결제 이벤트 처리 결과를 저장합니다.

- 좌석 조회, 기본 5분 선점, 사용자 선점 취소
- 요청 키를 통한 선점 생성 멱등성
- 결제 준비, 승인·취소 이벤트의 중복·역순·지연 처리
- 만료 후 재선점, 제한된 기간의 예외 확정, 확정 불가 결제의 후속 조치 기록
- 실제 PostgreSQL 자동화 테스트 93개 및 별도 JVM 재시작 검증
- 공식 조건의 선점 부하 시험과 주요 API·경합 시나리오 관측

문서: [설계 결정](DECISIONS.md) · [미구현 범위와 한계](NOT-DONE.md) · [AI 활용](AI-USAGE.md) · [부하 결과·개선 후보](reports/LOAD-TEST.md)

## 1. 실행

필요 환경은 **JDK 17, Docker Desktop/Compose**입니다. Gradle은 포함된 Wrapper를 사용합니다. 부하 시험 보조 도구에는 Python 3도 필요합니다. 프로젝트 루트를 모든 명령의 작업 디렉터리로 사용합니다.

### DB와 설정

처음 실행할 때만 설정 예제를 복사하고 비밀번호를 변경합니다. 기존 `.env`는 덮어쓰지 않습니다.

```bash
cp .env.example .env
```

`.env`는 `KEY=VALUE` 형식이며 Compose와 Spring이 함께 읽습니다. 따옴표·`export` 없이 작성하고 저장소에 커밋하지 않습니다.

| 설정 | 기본 예시 |
|---|---|
| POSTGRES_DB | mailplug |
| POSTGRES_USER | mailplug |
| POSTGRES_PASSWORD | 로컬에서 지정 |
| POSTGRES_PORT | 5432 |

```bash
docker compose up -d --wait postgres
```

**빈 DB에 한 번만** 스키마를 적용합니다. 기존 데이터베이스에 재실행하거나 테이블을 삭제할 필요는 없습니다.

```bash
docker compose exec -T postgres sh -c 'exec psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 --single-transaction -c "SET LOCAL search_path TO public" -f -' < src/main/resources/schema.sql
```

DDL은 [schema.sql](src/main/resources/schema.sql) 하나로 관리하며 자동 생성·초기화는 비활성화했습니다. Flyway를 사용하지 않습니다. PostgreSQL 데이터는 Compose named volume에 유지됩니다.

### 앱 실행

```bash
./gradlew bootRun
```

기본 주소는 `http://localhost:8080`입니다. IntelliJ에서는 Project SDK/Gradle JVM을 JDK 17, 실행 디렉터리를 프로젝트 루트로 지정한 뒤 `SeatReservationApplication`을 실행합니다. 기존 `SPRING_DATASOURCE_*` 환경변수가 남아 있으면 파일 설정보다 우선할 수 있습니다.

로컬 확인 환경: Java 17.0.20, Spring Boot 4.1.1, Gradle 9.7.1, PostgreSQL 18.6. PostgreSQL은 Compose의 고정 이미지 버전을 사용합니다.

### 초기 데이터

```bash
docker compose exec postgres sh -c 'exec psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
```

접속한 뒤 아래 SQL을 실행합니다. 실행마다 새 공연과 세 좌석이 생기며, 반환된 실제 ID를 API에 사용합니다.

```sql
WITH added AS (
    INSERT INTO performance(name) VALUES ('테스트 공연') RETURNING id
)
INSERT INTO performance_seat(performance_id, seat_number, status)
SELECT p.id, 'A' || n, 'AVAILABLE'
FROM added p CROSS JOIN generate_series(1, 3) AS n
RETURNING performance_id, id, seat_number;
```

## 2. API

인증은 과제 범위에 따라 생략하고 `X-User-Id`를 신뢰합니다. 내부 ID는 JSON 숫자, 사용자·요청 키·이벤트 ID는 문자열입니다. 이벤트 경로는 결제 도메인 아래의 `/payments/events`로 묶었고, 상태값은 코드·DB의 enum 이름과 일치하는 대문자를 사용했습니다.

| 기능 | 요청 | 주요 입력 | 성공 응답 |
|---|---|---|---|
| 공연 좌석 목록·상태 조회 | GET /performances/{id}/seats | 공연 ID | 200: 공연·좌석 목록·상태·유효 만료 시각 |
| 선택한 좌석 전체 선점 | POST /holds | X-User-Id, Idempotency-Key, performanceId, seatIds | 최초 201 / 동일 요청 재현 200 |
| 사용자 선점 취소·좌석 해제 | DELETE /holds/{holdId} | X-User-Id | 최초·반복 취소 204 |
| 결제 준비·기존 결제 조회 | POST /holds/{holdId}/payment | X-User-Id | 200: paymentId, holdId, 현재 결제 status |
| 결제 승인·취소 이벤트 수신 및 반영 | POST /payments/events | eventId, paymentId, holdId, status, occurredAt | 200: eventId, processingResult, reasonCode |

좌석 ID는 양수이며 빈 목록·중복 좌석은 거절합니다. 사용자 ID·요청 키·이벤트 ID는 1~128자이며 빈 값과 앞뒤 공백을 허용하지 않습니다. UUID 형식은 강제하지 않습니다. `occurredAt`은 Z 또는 ±HH:MM 오프셋이 필수이고 소수 초는 최대 6자리입니다.

### 결제 준비 API를 추가한 이유와 흐름

`POST /holds/{holdId}/payment`는 과제의 필수 API 외에 추가한 보조 API입니다. 결제 이벤트를 받기 전에 선점과 결제를 연결하고 서버에서 `paymentId`를 발급하기 위해 사용합니다. 승인보다 취소 이벤트가 먼저 도착해도 어떤 선점의 결제인지 확인할 수 있습니다.

1. **선점 생성:** `POST /holds`로 좌석을 선점하고 `holdId`를 받습니다.
2. **결제 준비:** 해당 선점으로 준비 API를 호출하면 `PENDING` 결제를 생성하고 `paymentId`를 반환합니다. 재호출하면 새 결제를 만들지 않고 기존 ID와 현재 상태를 반환합니다.
3. **이벤트 전송:** 실제 결제 제공자 연동 대신 테스트 발신자가 위 `paymentId`·`holdId`로 `POST /payments/events`에 승인 또는 취소 이벤트를 보냅니다. 서버는 이벤트와 현재 선점 상태를 검증해 좌석 확정·해제 또는 후속 조치 필요를 반영합니다.

결제 준비 자체는 외부 결제 요청이나 좌석 확정을 수행하지 않습니다. 아래 예시는 준비 API에서 받은 식별자로 승인 이벤트를 보내는 정상 흐름입니다.

### 선점 → 결제 준비 → 승인 예시

아래 ID는 예시입니다. 공연·좌석은 초기 SQL 출력으로, holdId와 paymentId는 앞 API 응답으로 바꿉니다.

```bash
curl http://localhost:8080/performances/1/seats

curl -i -X POST http://localhost:8080/holds \
  -H 'Content-Type: application/json' \
  -H 'X-User-Id: user-a' -H 'Idempotency-Key: reserve-1' \
  -d '{"performanceId":1,"seatIds":[1,2]}'

curl -X POST http://localhost:8080/holds/1/payment \
  -H 'X-User-Id: user-a'

curl -X POST http://localhost:8080/payments/events \
  -H 'Content-Type: application/json' \
  -d '{"eventId":"approval-1","paymentId":1,"holdId":1,"status":"APPROVED","occurredAt":"2026-10-04T01:00:00Z"}'
```

선점 성공 본문은 `holdId`, `performanceId`, 정렬된 `seatIds`, `status`, UTC Z 형식의 `expiresAt`입니다. 승인된 좌석의 취소는 새로운 eventId로 `CANCELLED` 이벤트를 전송합니다. 아직 판매 확정되지 않은 선점의 사용자 취소는 아래와 같습니다.

```bash
curl -i -X DELETE http://localhost:8080/holds/1 -H 'X-User-Id: user-a'
```

### 오류와 재전송

오류 본문은 `{"code":"SEAT_UNAVAILABLE","message":"요청한 좌석 전체를 선점할 수 없습니다."}` 형식입니다.

| HTTP | 대표 code | 처리 |
|---|---|---|
| 400 | INVALID_REQUEST | 형식 검증 실패 |
| 403 | HOLD_FORBIDDEN | 선점 소유자가 아님 |
| 404 | PERFORMANCE_NOT_FOUND, SEAT_NOT_FOUND, HOLD_NOT_FOUND, PAYMENT_NOT_FOUND | 대상 없음 |
| 409 | SEAT_UNAVAILABLE, SEAT_PERFORMANCE_MISMATCH | 좌석 가용성·공연 불일치 |
| 409 | IDEMPOTENCY_KEY_REUSED, EVENT_ID_CONFLICT | 같은 식별자의 다른 내용 |
| 409 | HOLD_NOT_PAYABLE, HOLD_ALREADY_CONFIRMED, PAYMENT_HOLD_MISMATCH | 상태·결제 연결 오류 |
| 503 | TEMPORARY_FAILURE | 잠금 대기 초과·일시적 DB 접근 실패 |
| 500 | INTERNAL_ERROR | 내부 정합성 오류 등 |

업무상 선점 거절은 같은 키에 보관합니다. 좌석이 나중에 비어도 재전송 결과는 유지하며 새로운 의도에는 새 키를 사용합니다. 기술 오류나 응답 유실에는 같은 키/이벤트 ID와 같은 내용으로 재전송합니다. 서버는 기존 커밋 결과를 우선 확인하고 롤백된 요청은 다시 판단하며 업무 전체를 자동 재시도하지 않습니다.

## 3. 주요 정책

| 상황 | 처리 |
|---|---|
| 선점 유효성 | 판단 시각 < expiresAt이면 유효, 같거나 이후면 만료 |
| 선점 재전송 | 기존 ID·최초 만료 시각을 유지하고 현재 상태 반환 |
| 만료 후 재선점 | 저장 상태가 HELD여도 시간 만료 시 가능, SOLD는 불가 |
| 결제 준비 재요청 | 선점당 하나의 기존 결제와 현재 상태 반환 |
| 만료 전 승인 | 전체 대상 좌석의 소유를 검증한 뒤 함께 SOLD로 확정 |
| 만료 후 승인 | 만료 후 5분 미만이고 전체 좌석이 가용할 때만 예외 확정 |
| 사용자 취소 또는 후속 조치 대상으로 이미 판정 | 늦은 승인으로 재확정하지 않음 |
| 제공자 취소 | 결제 취소·권리 종료·현재 소유 좌석 해제를 함께 처리 |
| 취소 후 승인 | 결제 CANCELLED 유지, 좌석 부활 없음 |

시간 판단은 필요한 잠금을 확보한 뒤 DB `clock_timestamp()`를 읽어 수행합니다. 만료 전에 판단했고 커밋에 성공했다면 커밋이 조금 늦어도 확정을 인정합니다. 롤백된 판단은 유지하지 않습니다.

| 속성 / 환경변수 | 기본값 |
|---|---|
| reservation.hold-duration / RESERVATION_HOLD_DURATION | 5m |
| reservation.lock-wait / RESERVATION_LOCK_WAIT | 3s |
| payment.late-approval-window / PAYMENT_LATE_APPROVAL_WINDOW | 5m |

잠금 대기는 개별 DB 잠금 획득의 제한이며 전체 HTTP 시간 제한은 아닙니다. 예외 확정 기간은 독점 선점 기간을 연장하지 않습니다.

### 승인됐지만 예약을 확정하지 못한 경우

결제 승인 사실과 이벤트 결과 `FOLLOW_UP_REQUIRED`, 사유, 후속 조치 `REQUIRED`를 같은 트랜잭션에 저장합니다. 이벤트 HTTP 200은 수신 처리 성공이며 예약 성공이나 환불 완료를 의미하지 않습니다. 실제 환불 호출은 구현하지 않았고, 제공자 취소 완료 이벤트를 받으면 후속 조치를 `COMPLETED`로 반영합니다.

운영 연동 시 사용자는 예약이 확정되지 않았고 결제 취소·환불 확인이 필요하다는 안내를 받아야 합니다. 운영자는 `REQUIRED` 건을 paymentId·원인 이벤트·사유로 확인하고 제공자 처리 결과를 대조하여 누락·중복 환불을 방지해야 합니다. 이 안내·운영 절차는 구현된 UI나 환불 작업자를 의미하지 않으며, 환불 완료 확인 전에는 완료로 안내하지 않습니다.

## 4. 설계 구조

| 테이블 | 역할 |
|---|---|
| performance / performance_seat | 공연·좌석, 현재 판매 상태와 소유 선점 |
| seat_hold | **선점 테이블**: 선점 한 건의 사용자·상태·생성/만료 시각 |
| hold_seat | **선점–좌석 관계 테이블**: hold_id와 performance_seat_id로 선점에 포함된 좌석을 연결 |
| hold_request | 사용자·요청 키, 요청 내용과 성공/거절 결과 |
| payment | 선점당 최대 하나의 결제 상태 |
| payment_event | 이벤트 입력과 처리 당시 결과 |
| payment_follow_up | 확정 불가 승인에 필요한 조치와 완료 여부 |

예를 들어 좌석 10·11을 한 번에 선점하면 `seat_hold`에는 선점 한 건, `hold_seat`에는 해당 선점과 각 좌석을 연결하는 두 건을 저장합니다. `hold_seat`은 원래 대상 좌석을 보존하며 현재 소유자는 `performance_seat.current_hold_id`로 구분합니다.

서비스의 `@Transactional(READ_COMMITTED)`과 DB 행 잠금을 사용합니다. 기존 선점 작업은 **선점 → 필요한 결제 → 좌석 ID 오름차순**으로 잠급니다. 신규 선점은 요청 키를 조정한 뒤 좌석을 잠그며 이전 선점 행의 상태를 갱신하지 않습니다. 상세한 대안과 장단점은 [DECISIONS](DECISIONS.md)에 정리했습니다.

## 5. 검증

PostgreSQL과 `.env`를 준비한 상태에서 실행합니다. 테스트는 전용 임시 스키마에 DDL을 적용하고 종료 시 본인이 만든 스키마만 제거합니다.

```bash
./gradlew test --rerun-tasks --console=plain
./gradlew build --console=plain
```

2026-10-04 전체 실행 결과는 **93개, 실패·오류·건너뜀 0**입니다. 이후 수행한 경계 테스트 2개는 이 전체 개수에 중복 가산하지 않았습니다.

| 테스트 클래스 | 개수 | 주요 검증 |
|---|---:|---|
| HoldIntegrationTests | 36 | 동시 선점 단일 성공, 다중 좌석 원자성, 요청 멱등성, 만료·취소·롤백 |
| PaymentIntegrationTests | 34 | 중복 판매 방지, 중복·역순·지연 이벤트, 경합, 저장·커밋 실패 |
| DatabaseSchemaTests | 21 | PK/FK/UNIQUE/CHECK, 상태 조합, 시간 정밀도 |
| SeatReservationApplicationTests | 1 | 실제 DB 연결·격리 수준 |
| PackagedApplicationTests | 1 | 실제 JAR HTTP 흐름 및 JVM 종료·재시작 후 판매·멱등성 유지 |

기본 보고서는 `build/reports/tests/test/index.html`입니다. JAR 시험은 Gradle이 먼저 bootJar를 만들고 별도 JVM·임의 로컬 포트를 사용합니다. 정상 종료 후 재시작을 검증했으며 처리 도중 강제 종료나 실제 네트워크 단절 시험은 아닙니다. 저장된 전체 실행 집계는 [검증 결과 요약](reports/evidence/test-summary.json)에서 확인할 수 있습니다.

## 6. 대표 부하 결과 — 신규 좌석 선점 API

아래는 **신규 좌석 선점 API `POST /holds`**의 측정 결과입니다. 각 요청은 새로운 요청 키로 전송했으며, 응답 시간은 선점 성공과 정상 거절을 모두 포함합니다.

공식 조건에 맞춰 **공연 1개·1,000석, 200 VU, 요청당 1~4석, 총 5,000건, 인기 100석에 요청 70% 집중**으로 측정했습니다. 5,000건 방식으로 약 8.219초에 완료했고 중단 반복은 없습니다.

| 항목 | 결과 |
|---|---:|
| 신규 선점 성공 / 정상 거절 | 419 / 4,581 |
| 기술 오류·예상 밖 결과 | 0 |
| 선점 HTTP 평균 / p95 / p99 | 320.17 / 564.87 / 670.82ms |
| 처리량 | 콘솔 약 601건/초, 요청 로그 구간 약 608건/초 |
| 성공 좌석 | 서로 다른 765석, 요청 집합·관계·소유 불일치 0 |
| 연결 획득 평균 / 사용 평균 | 301.93 / 16.35ms |
| 풀 최대 연결 / 관측 대기 스레드 최대 | 10 / 189 |

### 가장 먼저 확인된 병목: DB 연결 획득 대기

**애플리케이션이 HikariCP에서 DB 연결을 빌리기 위해 기다리는 구간이 주요 지연 지점으로 관측되었습니다.**

- HTTP 평균 응답 시간 **320.17ms**에 비해 연결 획득 평균 시간이 **301.93ms**로 크게 나타났습니다.
- 관측 시 사용 중인 연결은 풀 상한인 **10개**에 도달했고, 연결 대기 스레드는 최대 **189개**였습니다.
- 연결을 빌린 뒤 반환할 때까지의 사용 평균은 **16.35ms**였습니다.

k6 요청 로그·원본 지표, 전후 DB 스냅샷과 Prometheus의 Hikari/JVM 지표를 함께 대조한 결과입니다. HTTP와 연결 지표는 집계 대상이 달라 개별 요청 시간을 정확히 분해한 값은 아닙니다. **병목이 관측된 위치는 연결 획득 대기이며, 근본 원인을 풀 크기 부족만으로 확정하지는 않았습니다.** 연결 점유 시간과 SQL 조회를 추가로 조사해 개선 후보를 정리했습니다.

### 개선 후보: Redis 대기열로 DB 진입량 제어(미구현)

**DB 연결을 얻기 전에 Redis Sorted Set의 순위와 Lua 스크립트를 이용해 처리 순서·진입량을 제어하는 방안**을 검토했습니다. 연결 풀에 요청이 한꺼번에 몰리는 현상을 완화하는 것이 목적이며, 기존 DB 트랜잭션·잠금·멱등성·만료 정책은 유지합니다. 아직 구현·측정하지 않았으므로 대기열 시간을 포함한 전체 지연과 처리량을 비교해야 효과를 판단할 수 있습니다. 상세 조건과 다른 개선 후보는 [부하 보고서](reports/LOAD-TEST.md#5-개선-후보미구현)에 정리했습니다.

### 결과 해석과 추가 측정

성공/거절 처리량을 합친 수치이며 초당 신규 예약 성공 수가 아닙니다. 앱·DB·발생기·관측기가 같은 Mac의 자원을 공유하고 실행이 짧아 운영 최대 용량을 의미하지 않습니다. 조회 관측기 중도 실패 등 개별 한계도 분리해 기록했습니다.

추가로 좌석 조회, 선점 재전송, 사용자 취소, 결제 준비·승인·취소 및 혼합 경합을 측정했습니다. [부하 보고서](reports/LOAD-TEST.md)에 시나리오별 결과와 정책·잠금 조건을 보존하는 개선 후보를 정리했으며, **후보를 실제 적용하거나 개선 효과를 측정하지는 않았습니다.** [재현 절차](load-tests/README.md)는 전용 DB·초기 데이터 준비부터 안내합니다.

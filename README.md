# Mailplug Seat Reservation

Java · Spring Boot · PostgreSQL 기반 좌석 선점 및 결제 이벤트 처리 과제.
업무 테이블 8개와 좌석 조회·다중 좌석 선점·요청 멱등성을 구현했다. 선점 취소와 결제 이벤트 처리는 다음 구현 범위다.

## PostgreSQL 실행

Docker Desktop과 Docker Compose가 필요하다. 프로젝트 루트에서 실행한다.

```sh
cp .env.example .env
```

`.env`의 `POSTGRES_PASSWORD`를 로컬 개발용 비밀번호로 변경한 뒤 실행한다.
이미 `.env`가 있다면 복사해서 덮어쓰지 않는다. `.env`는 Git에서 제외한다.

```sh
docker compose up -d --wait postgres
docker compose ps
```

| 항목 | 기본값 |
|---|---|
| PostgreSQL 이미지 | `postgres:18.6-bookworm` |
| 호스트 | `127.0.0.1` |
| 포트 | `5432` (`POSTGRES_PORT`로 변경 가능) |
| 데이터베이스 | `mailplug` |
| 개발용 사용자 | `mailplug` |
| 비밀번호 | 로컬 `.env`의 `POSTGRES_PASSWORD` |
| JDBC URL | `jdbc:postgresql://127.0.0.1:5432/mailplug` |
| DB 시간대 | `UTC` |

이 사용자 계정은 공식 이미지가 생성하는 로컬 개발용 관리자 계정이다.
현재 `application.yaml`은 `spring.config.import`로 프로젝트 루트의 `.env`를 읽는다.
Compose와 Spring Boot가 같은 로컬 설정 파일을 사용하며 IDE에 비밀번호를 다시 입력할 필요가 없다.
공유 파일은 따옴표·`export` 없이 `KEY=VALUE` 형식으로 작성한다. Spring은 이 파일을 properties 형식으로 읽으므로
역슬래시·변수 치환 등 두 파서에서 의미가 다른 문법은 피한다.

```sh
docker compose exec postgres psql -U mailplug -d mailplug
```

접속 후 `SELECT version();`, `SHOW transaction_isolation;`, `SHOW timezone;`으로 확인할 수 있다.

## Spring Boot 실행과 연결 검증

JDK 17과 실행 중인 PostgreSQL이 필요하다. Gradle은 프로젝트의 Wrapper(`./gradlew`)를 사용한다.
프로젝트 루트를 실행 작업 디렉터리로 사용한다. `.env`의 `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`,
`POSTGRES_PORT`를 읽어 연결하며 `.env`가 없으면 시작에 실패한다.
기존 실행 환경에 남아 있는 `SPRING_DATASOURCE_*` 변수는 파일 설정을 덮어쓸 수 있으므로 확인한다.

### IntelliJ

1. Gradle 프로젝트를 동기화하고 Project SDK와 Gradle JVM을 JDK 17로 지정한다.
2. `SeatReservationApplication`의 실행 구성에서 Working directory를 프로젝트 루트로 지정한다.
3. 실행하여 애플리케이션과 DB 연결 풀의 시작 로그를 확인한다. 기본 HTTP 포트는 8080이다.
4. 테스트 및 Gradle `build`도 프로젝트 루트에서 실행한다. `.env`와 비밀번호를 Git에 추가하지 않는다.

### 터미널 (zsh/bash)

`.env`와 PostgreSQL을 준비한 뒤 프로젝트 루트에서 실행한다.

```sh
./gradlew --version
./gradlew build
./gradlew bootRun
```

기동 확인 후 `Ctrl+C`로 종료한다.

`build`에 포함된 연결 테스트는 실제 애플리케이션 DataSource로 PostgreSQL에 접속한다.
읽기 전용 트랜잭션에서 `SELECT 1`, DB·사용자 식별, `READ COMMITTED` 적용값을 검증하고 세션 시간대를 기록한 뒤 롤백한다.
DB가 꺼져 있거나 `.env`의 연결 정보가 잘못되면 테스트가 실패한다. 결과는 `build/reports/tests/test/index.html`에서 확인할 수 있다.
테스트를 다시 실행하려면 `./gradlew test --rerun-tasks`를 사용한다.

DB 서버의 UTC 설정과 JDBC 연결의 세션 시간대는 구분하여 확인한다. 이 단계에서는 관측한 시간대를 기록하며 업무 트랜잭션의 시각 처리 방법은 이후 구현한다.
`spring.jpa.hibernate.ddl-auto=none`, `spring.sql.init.mode=never`로 Hibernate의 스키마 생성과 기본 SQL 초기화를 비활성화했다.
스키마는 아래 `schema.sql`을 수동 실행해 적용한다. 애플리케이션 시작 시 자동 적용하지 않는다.
연결 테스트의 쿼리 자체는 읽기 전용이다.

2026-10-03 로컬 검증: Java 17.0.20·Gradle 9.7.1·Spring Boot 4.1.1·PostgreSQL 18.6에서
`build` 성공, 연결 테스트 1개 통과, `bootRun`의 8080 포트 기동 및 PostgreSQL 연결을 확인했다.
테스트 연결의 DB·사용자는 `mailplug`, 격리 수준은 `read committed`, 세션 시간대는 `Asia/Seoul`이었다.
기동 확인 후 SIGINT로 종료했으며 Gradle 종료 코드는 130이었다.

## 스키마 적용과 제약조건 테스트

`src/main/resources/schema.sql`은 공연·좌석·선점·선점 좌석·선점 요청·결제·결제 이벤트·결제 후속 조치의
8개 테이블과 PK·FK·UNIQUE·CHECK 제약을 생성한다. 각 테이블 위에 역할을 설명하는 한글 주석이 있다.

새로운 빈 DB에서 프로젝트 루트의 아래 명령을 **한 번** 실행한다. 컨테이너에 설정된 DB·사용자로 접속하며
첫 SQL 오류에서 중단하고 전체 DDL을 하나의 트랜잭션으로 처리한다.

```sh
docker compose exec -T postgres sh -c 'exec psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 --single-transaction -c "SET LOCAL search_path TO public" -f -' < src/main/resources/schema.sql
```

이미 테이블이 있는 DB에 전체 파일을 다시 실행하지 않는다. 기존 테이블은 삭제하거나 재생성하지 않는다.
DDL 파일은 `src/main/resources/schema.sql` 하나만 유지한다.
현재 개발 DB에는 이미 8개 업무 테이블이 적용되어 있으므로 재실행할 필요가 없다.
Flyway 의존성은 제거했다. 전환 전 생성된 `flyway_schema_history`는 이력으로 남아 있지만 현재 애플리케이션에서 사용하지 않는다.
이후 스키마 변경 시 기존 DB에 반영할 ALTER SQL도 별도로 검토한다.

`DatabaseSchemaTests`는 같은 PostgreSQL에 실행마다 고유한 `db01_test_*` 스키마를 만들고
`schema.sql`을 직접 읽어 테이블 생성, 제약조건 위반, 정상적인 여러 좌석·과거 선점 관계,
요청 상태 조합 및 마이크로초 시각 보존을 검사한다. 결제 이벤트 종류·결과·사유의 64개 조합,
후속 조치 상태·시각의 12개 조합, 중복·FK·삭제 연쇄 방지도 검증한다.
테스트 데이터는 롤백하며 테스트가 만든 스키마만 종료 시 제거한다. 기본 스키마의 업무 데이터는 삭제하지 않는다.
테스트 프로세스가 강제 종료되면 임시 스키마가 남을 수 있다.

자세한 테이블 관계·제약의 범위·미결 항목은 [스키마 설계](docs/SCHEMA.md)에 정리한다.
DatabaseSchemaTests는 DB 제약 검증이며 선점 API의 동시성·원자성은 아래 HoldIntegrationTests에서 별도로 검증한다.

2026-10-03 DB-01 검증: `./gradlew clean build --console=plain` 성공, 스키마 테스트 21개와 연결 테스트 1개 통과.
이전 개발 DB의 두 테이블 추가 적용 전후 기존 6개 테이블 및 Flyway 이력의 테이블 식별자·행 수·행 내용 해시가 동일했다.
실제 환불 실행·배치·작업자는 구현하지 않는다. 후속 조치 테이블의 존재나 COMPLETED 테스트 데이터는 실제 환불 실행을 뜻하지 않는다.

## 좌석 조회와 선점 API (HOLD-01)

사용자 ID는 입력을 신뢰하며 인증 기능은 제공하지 않는다. 내부 ID는 JSON 숫자다.
`X-User-Id`와 `Idempotency-Key`는 1~128자 문자열이고 빈 값·공백만 있는 값·앞뒤 공백은 거절한다.
대소문자를 구분하고 UUID 형식을 강제하지 않는다. 좌석 ID는 양수이며 빈 목록·중복 좌석을 거절한다.
이 입력 제한과 헤더·응답 형식은 이번 구현 선택이며 사용자 검토 대상이다.

| 요청 | 동작 |
|---|---|
| GET /performances/{performanceId}/seats | 좌석 ID·번호·현재 가용 상태·유효한 선점 만료 시각 조회 |
| POST /holds | 요청한 좌석 전체 선점. X-User-Id와 Idempotency-Key 헤더 필수 |

예시의 공연·좌석 ID는 실제 DB의 값으로 바꾼다. 공연·좌석 등록 API나 자동 데이터 삽입은 제공하지 않는다.
빈 DB에서 확인할 데이터가 필요하면 아래 SQL을 직접 실행할 수 있다. 실행할 때마다 새 공연과 좌석 3개를 추가하며 기존 데이터는 삭제하지 않는다.

```sql
WITH added_performance AS (
    INSERT INTO performance(name) VALUES ('테스트 공연') RETURNING id
)
INSERT INTO performance_seat(performance_id, seat_number, status)
SELECT p.id, 'A' || n, 'AVAILABLE'
FROM added_performance p CROSS JOIN generate_series(1, 3) AS n
RETURNING performance_id, id, seat_number;
```

```sh
curl http://localhost:8080/performances/1/seats
curl -i -X POST http://localhost:8080/holds \
  -H 'Content-Type: application/json' \
  -H 'X-User-Id: user-a' \
  -H 'Idempotency-Key: first-request' \
  -d '{"performanceId":1,"seatIds":[1,2]}'
```

성공 본문은 `holdId`, `performanceId`, 정렬한 `seatIds`, `status`, UTC Z 형식 `expiresAt`을 반환한다.
최초 생성은 201, 같은 키·같은 내용의 성공 재조회는 200이다. 재전송 시 같은 선점 ID와 최초 만료 시각을 유지하고
현재 상태를 반환한다. 만료 정리가 없어도 기한이 지난 HELD는 EXPIRED로 응답하며 DB 상태를 갱신하지 않는다.
좌석 조회에서는 만료된 HELD를 AVAILABLE로 표시한다. 조회 결과는 그 시점의 정보이며 선점 성공을 보장하지 않는다.
SOLD는 선점 기한이 지나도 SOLD로 유지한다.

| HTTP | code | 요청 결과 보관 |
|---|---|---|
| 400 | INVALID_REQUEST | 형식 오류는 보관하지 않음 |
| 404 | PERFORMANCE_NOT_FOUND, SEAT_NOT_FOUND | 유효한 선점 요청의 대상 부재는 거절 결과 보관. 조회 오류는 미보관 |
| 409 | SEAT_PERFORMANCE_MISMATCH, SEAT_UNAVAILABLE | 거절 결과 보관, 동일 키의 재요청에 재사용 |
| 409 | IDEMPOTENCY_KEY_REUSED | 기존 키를 다른 내용에 재사용. 기존 결과 보존 |
| 503 | TEMPORARY_FAILURE | 잠금 대기 초과·DB 접근 실패 등. 최종 거절로 보관하지 않음 |
| 500 | INTERNAL_ERROR | 정합성 오류 등. 전체 롤백, 새 최종 결과 보관 없음 |

오류 본문은 `{"code":"SEAT_UNAVAILABLE","message":"요청한 좌석 전체를 선점할 수 없습니다."}` 형태다.
성공·거절의 커밋 후 응답하며, DB 접속 실패나 응답 유실로 결과가 불명확하면 **같은 키·같은 내용**으로 재전송한다.
서버 내부 자동 재시도는 하지 않는다. 기존 커밋 결과를 먼저 재사용하며 롤백된 요청은 당시 가용성을 다시 판단한다.

설정 파일을 수정하지 않고 실행 환경변수 또는 Spring 속성으로 다음 기본값을 변경할 수 있다.

| Spring 속성 | 환경변수 | 기본값 |
|---|---|---|
| reservation.hold-duration | RESERVATION_HOLD_DURATION | 5m |
| reservation.lock-wait | RESERVATION_LOCK_WAIT | 3s |

잠금 대기는 트랜잭션 내부의 PostgreSQL `lock_timeout`으로 제한한다. 개별 잠금 획득 대기의 한도이며 전체 HTTP 처리시간 한도는 아니다.
공유 DB의 `(user_id, idempotency_key)` PK와 `INSERT ... ON CONFLICT DO NOTHING`으로 같은 키를 조정한다.
다음 문장의 새 스냅샷에서 기존 결과를 읽고, 신규 요청만 `ORDER BY id FOR UPDATE`로 좌석을 잠근다.
잠금 후 `clock_timestamp()`를 읽어 기한을 계산한다. 만료된 좌석의 이전 선점은 일반 조회하며 변경 잠금을 얻거나 상태를 정리하지 않는다.
5개 도메인 저장소는 `JpaRepository`를 상속한다. 기본 저장·조회는 Spring Data JPA에 맡기고 요청 키 INSERT와 좌석 잠금은 네이티브 `@Query`로 선언한다.
서비스의 `@Transactional`이 READ COMMITTED 범위를 지정하고, 공통 `PersistenceConfiguration`의 `JpaTransactionManager`가 커밋·롤백을 관리한다.
DB 시각과 lock_timeout 설정만 `DatabaseOperations`의 JDBC를 사용하며 같은 DataSource의 트랜잭션에 참여한다. 서비스에서 EntityManager를 직접 생성하지 않는다.

`HoldIntegrationTests`는 실제 PostgreSQL의 고유 `hold01_test_*` 스키마에서 Spring MVC 요청과 서비스 트랜잭션을 검증한다.
동시 동일 키·다른 내용, 겹치는 좌석 집합, 커밋/롤백 대기, 503 후 재시도, 중간 저장 오류의 전체 롤백,
만료 직전·경계, 이전 선점 잠금과의 분리, 다른 서비스 인스턴스의 결과 재사용을 확인한다. 테스트마다 한글 @DisplayName을 작성했다.
테스트의 소유 스키마만 정리하며 실제 업무 스키마를 초기화하지 않는다. 프로세스 강제 종료 시 임시 스키마가 남을 수 있다.

2026-10-03 HOLD-01 검증: `./gradlew build --console=plain` 성공. 통합 테스트 25개 + 제약 21개 + 연결 1개 = **47개 통과**. JpaRepository·서비스 @Transactional 전환 후 커밋 실패 롤백 테스트를 포함해 재검증했다.
실제 별도 서버 프로세스 재시작·배포나 결제 승인 경합을 검증한 것은 아니다. 다음 범위와 한계는 [NOT-DONE.md](NOT-DONE.md)를 따른다.

### 클래스 역할과 패키지

도메인별 패키지에 엔티티·DTO·enum·저장소·서비스를 분리했다. 엔티티는 JPA로 매핑하며 클래스·함수·생성자에 한글 설명 주석을 작성한다.

| 구성 | 역할 |
|---|---|
| hold/HoldController·HoldService | 선점 HTTP 입력·응답, 요청 검증·재전송·가용성 판단·트랜잭션 관리 |
| performanceseat/PerformanceSeatController·PerformanceSeatService | 공연 좌석 조회와 만료를 반영한 응답 |
| 각 도메인의 repository | JpaRepository 기본 CRUD, 요청 키 조정과 좌석 잠금·조회 쿼리 |
| 각 도메인의 entity | 공연·좌석·선점·요청 기록·원래 좌석 관계의 JPA 매핑 |
| hold/config | 선점 기간·잠금 대기 설정과 바인딩 |
| common/config/PersistenceConfiguration | JpaTransactionManager 공통 빈 등록 |
| common/persistence/DatabaseOperations | 같은 트랜잭션에서 DB 시각 조회와 잠금 대기 설정 |
| common/exception/ApiExceptionHandler | 서비스 실행·커밋 단계의 오류를 트랜잭션 종료 후 HTTP 응답으로 변환 |
| common/exception·dto | 공통 예외·오류 코드·HTTP 오류 응답 |

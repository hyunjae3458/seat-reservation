# Mailplug Seat Reservation

Java · Spring Boot · PostgreSQL 기반 좌석 선점 및 결제 이벤트 처리 과제.
Spring Boot와 PostgreSQL 연결 및 업무 테이블 8개의 스키마·제약 검증을 완료했다. 애플리케이션 API는 아직 구현하지 않았다.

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
현재 테스트는 DB 제약 검증이며 좌석 선점 API의 동시성·원자성 검증은 이후 기능 구현에 포함한다.

2026-10-03 DB-01 검증: `./gradlew clean build --console=plain` 성공, 스키마 테스트 21개와 연결 테스트 1개 통과.
이전 개발 DB의 두 테이블 추가 적용 전후 기존 6개 테이블 및 Flyway 이력의 테이블 식별자·행 수·행 내용 해시가 동일했다.
실제 환불 실행·배치·작업자는 구현하지 않는다. 후속 조치 테이블의 존재나 COMPLETED 테스트 데이터는 실제 환불 실행을 뜻하지 않는다.

## 중지와 데이터 보관

```sh
docker compose stop postgres
docker compose start postgres
```

데이터는 `postgres-data` 명명 볼륨에 보관한다. `docker compose down`은 컨테이너를 제거하지만 볼륨은 유지한다.
`docker compose down -v`는 DB 데이터도 삭제하므로 초기화가 필요할 때만 사용한다.
기존 데이터가 있으면 `.env`의 사용자·DB·비밀번호를 바꿔도 기존 DB 계정이 자동 변경되지 않는다.

## 설계 기록

- [설계 결정](DECISIONS.md)
- [트랜잭션별 처리 흐름](docs/TRANSACTION-FLOWS.md)
- [AI 활용 기록](AI-USAGE.md)

원본 과제 PDF와 개인 논의·정책 작업 기록은 로컬에서 관리하며 Git 추적에서 제외한다.
업무 테스트·부하 측정 결과는 해당 기능 구현 후 추가한다.

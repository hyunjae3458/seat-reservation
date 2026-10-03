# Mailplug Seat Reservation

Java · Spring Boot · PostgreSQL 기반 좌석 선점 및 결제 이벤트 처리 과제.
Spring Boot와 PostgreSQL의 연결을 검증했으며 애플리케이션 API와 업무 스키마는 아직 구현하지 않았다.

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
Compose의 `.env`는 IntelliJ의 Spring Boot 실행 설정에 자동 적용되지 않으므로 애플리케이션 연결은 별도로 구성한다.

```sh
docker compose exec postgres psql -U mailplug -d mailplug
```

접속 후 `SELECT version();`, `SHOW transaction_isolation;`, `SHOW timezone;`으로 확인할 수 있다.

## Spring Boot 실행과 연결 검증

JDK 17과 실행 중인 PostgreSQL이 필요하다. Gradle은 프로젝트의 Wrapper(`./gradlew`)를 사용한다.
다음 세 환경변수를 애플리케이션과 테스트 실행 환경에 설정한다.

| 변수 | 로컬 Compose 기본 구성의 값 |
|---|---|
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://127.0.0.1:5432/mailplug` |
| `SPRING_DATASOURCE_USERNAME` | `mailplug` |
| `SPRING_DATASOURCE_PASSWORD` | 기존 `.env`의 `POSTGRES_PASSWORD` 값 |

`.env`의 DB 이름·사용자·호스트 포트를 변경했다면 URL과 사용자도 맞춘다.
비밀번호는 URL에 넣지 않고 별도 변수로 전달한다. IntelliJ Database 도구의 접속 정보도 실행 구성에 자동 전달되지 않는다.

### IntelliJ

1. Gradle 프로젝트를 동기화하고 Project SDK와 Gradle JVM을 JDK 17로 지정한다.
2. `SeatReservationApplication`의 실행 구성에서 Environment variables에 위 세 변수를 입력한다.
3. 실행하여 애플리케이션과 DB 연결 풀의 시작 로그를 확인한다. 기본 HTTP 포트는 8080이다.
4. 테스트 및 Gradle `build` 실행 구성에도 같은 환경변수를 입력한다. 실행 구성을 프로젝트 파일로 공유하거나 비밀번호를 Git에 추가하지 않는다.

### 터미널 (zsh/bash)

프로젝트 루트의 같은 터미널에서 아래 명령을 실행한다. 비밀번호는 숨김 입력으로 받아 명령 이력에 직접 적지 않는다.

```sh
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/mailplug'
export SPRING_DATASOURCE_USERNAME='mailplug'
printf 'DB password: '
read -r -s SPRING_DATASOURCE_PASSWORD
printf '\n'
export SPRING_DATASOURCE_PASSWORD

./gradlew --version
./gradlew build
./gradlew bootRun
```

기동 확인 후 `Ctrl+C`로 종료한다. 해당 터미널에서 작업을 마치면 `unset SPRING_DATASOURCE_PASSWORD`로 변수를 해제할 수 있다.

`build`에 포함된 연결 테스트는 실제 애플리케이션 DataSource로 PostgreSQL에 접속한다.
읽기 전용 트랜잭션에서 `SELECT 1`, DB·사용자 식별, `READ COMMITTED` 적용값을 검증하고 세션 시간대를 기록한 뒤 롤백한다.
DB가 꺼져 있거나 환경변수가 없으면 테스트가 실패한다. 결과는 `build/reports/tests/test/index.html`에서 확인할 수 있다.
테스트를 다시 실행하려면 `./gradlew test --rerun-tasks`를 사용한다.

DB 서버의 UTC 설정과 JDBC 연결의 세션 시간대는 구분하여 확인한다. 이 단계에서는 관측한 시간대를 기록하며 업무 트랜잭션의 시각 처리 방법은 이후 구현한다.
`spring.jpa.hibernate.ddl-auto=none`, `spring.sql.init.mode=never`로 자동 스키마 생성·SQL 초기화를 비활성화했다.
현재 연결 검증은 업무 테이블을 생성하거나 데이터를 변경하지 않는다.

2026-10-03 로컬 검증: Java 17.0.20·Gradle 9.7.1·Spring Boot 4.1.1·PostgreSQL 18.6에서
`build` 성공, 연결 테스트 1개 통과, `bootRun`의 8080 포트 기동 및 PostgreSQL 연결을 확인했다.
테스트 연결의 DB·사용자는 `mailplug`, 격리 수준은 `read committed`, 세션 시간대는 `Asia/Seoul`이었다.
기동 확인 후 SIGINT로 종료했으며 Gradle 종료 코드는 130이었다.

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

# Mailplug Seat Reservation

Java · Spring Boot · PostgreSQL 기반 좌석 선점 및 결제 이벤트 처리 과제.
현재 PostgreSQL 개발 환경을 구성하는 단계이며 애플리케이션 API와 스키마는 아직 구현하지 않았다.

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
Compose의 `.env`는 향후 IntelliJ의 Spring Boot 실행 설정에 자동 적용되지 않으므로 애플리케이션 연결은 별도로 구성한다.

```sh
docker compose exec postgres psql -U mailplug -d mailplug
```

접속 후 `SELECT version();`, `SHOW transaction_isolation;`, `SHOW timezone;`으로 확인할 수 있다.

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
테스트·부하 측정·최종 실행 방법은 구현 후 실제 검증 결과로 추가한다.

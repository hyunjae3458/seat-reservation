# 부하 시험 재현

공식 선점 조건의 재현 절차와 추가 시나리오 실행기를 안내합니다. 기존 측정 결과·한계는 [부하 보고서](../reports/LOAD-TEST.md)에 있습니다. 부하 발생은 Docker k6 2.3.0, 데이터 준비·DB 대조는 Python 3 표준 라이브러리와 컨테이너의 psql을 사용합니다.

## 1. 전용 DB 준비

프로젝트 루트에서 [기본 DB 실행](../README.md#1-실행)을 마칩니다. 기존 개발 데이터를 수정하지 않도록 전용 DB를 사용합니다. 아래 생성 명령은 처음 한 번만 실행하고 이미 존재한다면 건너뜁니다.

```bash
docker compose exec postgres sh -c 'exec createdb -U "$POSTGRES_USER" seat_load_test'
```

전용 DB가 비어 있을 때만 DDL을 적용합니다.

```bash
docker compose exec -T postgres sh -c 'exec psql -X -U "$POSTGRES_USER" -d seat_load_test -v ON_ERROR_STOP=1 --single-transaction -c "SET LOCAL search_path TO public" -f -' < src/main/resources/schema.sql
```

프로젝트의 `.env`를 유지한 채 시험 앱을 별도 실행 구성으로 시작합니다. 아래는 기본 DB 포트 5432 기준이며 POSTGRES_PORT를 바꿨다면 URL도 맞춥니다. 기존 8080 앱은 먼저 종료하고 시험 동안 앱을 하나만 실행합니다.

```bash
SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/seat_load_test?ApplicationName=seat-load-test' ./gradlew bootRun
```

기본 선점 5분, 예외 확정 상한 5분, 연결 풀 설정을 유지하고 SQL DEBUG는 끕니다. 실행기는 이름이 seat-load-test인 DB 연결과 대상 DB를 검사합니다. IntelliJ에서는 같은 JDBC URL을 실행 구성 환경변수로 지정할 수 있습니다.

## 2. 관측 시작

별도 터미널에서 실행합니다.

```bash
docker compose up -d prometheus grafana
curl -fsS http://localhost:8080/actuator/health
curl -fsS http://localhost:9090/api/v1/targets
```

Prometheus target이 정상이고 최근 수집이 진행되는지 확인합니다. Grafana는 `http://localhost:3000`, 데이터 소스 URL은 Compose 내부의 `http://prometheus:9090`입니다. 개인 대시보드는 자동 배포하지 않으므로 아래 지표를 직접 추가하거나 Prometheus에서 조회합니다.

| 목적 | Prometheus 지표 |
|---|---|
| 연결 상태 | hikaricp_connections_active / idle / pending / max |
| 획득·사용 시간 | hikaricp_connections_acquire_seconds_sum/count, hikaricp_connections_usage_seconds_sum/count |
| 연결 시간 초과 | hikaricp_connections_timeout_total |
| 앱 CPU·힙·GC | process_cpu_usage, jvm_memory_used_bytes{area="heap"}, jvm_gc_pause_seconds_sum/count |

평균은 측정 전후 누적 sum의 증가량 ÷ count 증가량으로 계산합니다. 카운터 초기화가 있거나 구간에 준비 요청이 섞였다면 이를 분리합니다. 서로 다른 지표를 HTTP 한 요청의 정확한 시간 분해로 해석하지 않습니다.

## 3. 공식 조건의 새 공연 준비

시험 DB에 접속합니다.

```bash
docker compose exec postgres sh -c 'exec psql -X -U "$POSTGRES_USER" -d seat_load_test'
```

아래 SQL은 실행마다 새 공연과 1,000석을 만들며 기존 공연을 초기화하지 않습니다. 반환된 실제 performance_id를 기록하고 psql에서 나옵니다.

```sql
WITH added AS (
    INSERT INTO performance(name) VALUES ('LOAD-BASELINE-01') RETURNING id
), seats AS (
    INSERT INTO performance_seat(performance_id, seat_number, status)
    SELECT p.id, 'S' || lpad(n::text, 4, '0'), 'AVAILABLE'
    FROM added p CROSS JOIN generate_series(1, 1000) AS n
    RETURNING performance_id
)
SELECT performance_id, count(*) AS seats FROM seats GROUP BY performance_id;
```

## 4. 검사와 실행

아래 read 명령을 실행한 뒤 실제 출력 ID를 입력합니다. 과거 시험의 ID 2를 그대로 재사용하지 않습니다.

```bash
read -r PERFORMANCE_ID
bash load-tests/run-hold-baseline.sh "$PERFORMANCE_ID" --check-only
```

사전 검사는 공연 이름·1,000석 가용·관계/요청 이력 없음·시험 DB 연결을 확인하며 HTTP 부하는 보내지 않습니다. 통과한 경우에만 실행합니다.

```bash
bash load-tests/run-hold-baseline.sh "$PERFORMANCE_ID"
```

- 200 VU·총 5,000건·요청당 1~4석, 인기 100석 70%, 고정 시드 20261004입니다.
- VU는 동시 사용자 수이며 200 RPS 설정이 아닙니다. 반복당 POST 하나, 자동 재시도·취소·sleep은 없습니다.
- API 준비 GET 1회는 전체 HTTP 5,001건에 포함되지만 hold 지표에서 제외합니다.
- 신규 201·정상 409/SEAT_UNAVAILABLE·기술 오류·계약 오류를 구분합니다. 완료 5,000·기술 실패 0·본문 검사 통과를 검사하지만 응답시간 SLO는 설정하지 않습니다.
- 실행 제한은 2분과 마무리 15초입니다. 중단 반복이 있거나 기간 중 만료가 발생하면 완료 시험과 같은 의미로 해석하지 않습니다.

요청량이 DB를 변경하므로 종료 후 같은 공연을 다시 사용하지 않습니다. 실패해도 먼저 저장 결과를 확인하고 필요하면 새 공연으로 실행합니다.

## 5. 결과와 원본 관측 보존

실행기가 출력한 `build/load-tests/hold-baseline-실행ID/`에 콘솔·HTML·요청 로그·k6 원본·DB 전후 요약·DB 대기 표본이 저장됩니다. 짧은 시험의 HTML은 콘솔 기반 대체 보고서일 수 있습니다. 결과를 보존하기 전에 Gradle clean을 실행하면 안 됩니다.

Prometheus 원본은 별도로 저장합니다. 예를 들어 부하 실행 **전** 아래 시각을 기록하고 3초 정도 수집을 기다립니다.

```bash
START=$(date +%s)
```

부하 종료 후에도 두 번 이상의 수집을 기다린 다음 종료 시각과 실제 결과 폴더를 지정합니다.

```bash
END=$(date +%s)
# 아래 경로는 실행기가 출력한 실제 폴더로 바꿉니다.
RUN_DIR='build/load-tests/hold-baseline-실제실행ID'
curl -fsSG http://localhost:9090/api/v1/query_range \
  --data-urlencode 'query={job="seat-reservation",__name__=~"up|hikaricp_.*|process_cpu_usage|system_cpu_usage|jvm_memory_used_bytes|jvm_gc_pause_seconds_.*"}' \
  --data-urlencode "start=$START" --data-urlencode "end=$END" \
  --data-urlencode 'step=1s' > "$RUN_DIR/prometheus-range.json"
```

이 파일은 Prometheus의 원본 응답입니다. 기존 추가 시나리오 분석기의 `prometheus-observed.json`은 수집 시각 등 메타데이터를 가진 별도 형식이므로 이름만 바꿔 대신 넣지 않습니다. Grafana 이동 평균과 전후 누적 평균도 구분합니다.

DB 전후 요약과 k6 체크만으로 최종 정합성을 선언하지 않습니다. 요청 로그와 hold_request·seat_hold·hold_seat·performance_seat를 대조해 성공 요청의 좌석 집합/소유/만료 시각, 거절의 새 선점 부재를 확인합니다. 응답 시간 초과가 있었다면 사용자·키로 실제 커밋 결과도 확인합니다. 동일 좌석의 복수 권리는 좌석 행 개수 대신 관계와 선점 상태를 연결해 검사해야 합니다.

기존 공식 시험의 [요청 로그](../reports/evidence/hold-baseline-20261004-130849-8TQc8p/requests.log)와 [DB 대조 스냅샷](../reports/evidence/hold-baseline-20261004-130849-8TQc8p/db-verification.json)을 검증 형식의 참고로 제공합니다. 새 시험의 DB 대조·평균 계산은 실행기만으로 모두 자동 완료되는 절차가 아닙니다.

## 6. 추가 시나리오

이들은 공식 선점 조건과 분리한 보조 시험입니다. 변경 시험은 새 공연을 생성하고 입력·DB 상태·TTL을 검사합니다. 기존 데이터를 삭제하거나 자동 재시도하지 않습니다.

| 대상 | 명령 |
|---|---|
| 좌석 목록 | `python3 load-tests/prepare-seat-list-available.py` 후 출력 ID로 `bash load-tests/run-seat-list-available-baseline.sh 실제ID` |
| 선점 재전송 | `bash load-tests/run-hold-replay-baseline.sh success` 또는 `rejected-after-release` |
| 사용자 취소 | `bash load-tests/run-hold-cancel-baseline.sh first` 또는 `repeat` |
| 결제 준비 | `bash load-tests/run-payment-preparation-baseline.sh first` 또는 `repeat` |
| 승인 이벤트 | `bash load-tests/run-payment-approval-baseline.sh first` 또는 `repeat` |
| 제공자 취소·역순 | `bash load-tests/run-provider-cancel-baseline.sh pending`, `approved`, `repeat`, `late` 중 하나 |
| 혼합 경합·만료 | `bash load-tests/run-mixed-expiry-baseline.sh` |

최초 변경은 보통 200 VU/1,000건, 반복은 200 VU/5,000건입니다. 혼합은 20 VU/400사례/780 HTTP이며 지정한 새 시험 선점의 시각을 조정해 만료 조건을 만듭니다. 실제 시간 경과 전체나 정확한 HTTP 도착 경계를 재현하는 데이터는 아닙니다. 정확한 경계는 통합 테스트에서 확인합니다.

준비·검사 중 실패, DB 관측기 실패와 실제 HTTP 실패를 구분합니다. 새 측정 결과가 기존 [보고서](../reports/LOAD-TEST.md)의 수치와 같을 필요는 없으며 환경·결과 분포·측정 한계를 함께 기록합니다.

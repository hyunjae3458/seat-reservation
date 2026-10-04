#!/usr/bin/env bash
# 확인용 공연 ID를 입력받아 k6를 실행하고 HTML 보고서와 콘솔 출력을 실행별로 보존한다.
set -euo pipefail

# 내장 HTML이 생략되는 짧은 실행에 사용할 요약 생성 도구를 먼저 확인한다.
if ! command -v python3 >/dev/null 2>&1; then
  echo '짧은 시험의 HTML 요약을 생성하려면 python3가 필요합니다.' >&2
  exit 2
fi

project_directory="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
smoke_performance_id="${1:-}"

if [[ -z "$smoke_performance_id" ]]; then
  read -r -p 'LOAD-SMOKE 공연의 숫자 ID를 입력하세요: ' smoke_performance_id
fi

if [[ ! "$smoke_performance_id" =~ ^[1-9][0-9]*$ ]]; then
  echo '공연 ID는 1 이상의 정수여야 합니다.' >&2
  exit 2
fi

# 기존 보고서를 덮어쓰지 않도록 실행마다 고유한 폴더를 만든다.
mkdir -p "$project_directory/build/load-tests"
report_directory="$(mktemp -d "$project_directory/build/load-tests/hold-smoke-$(date +%Y%m%d-%H%M%S)-XXXXXX")"
echo "결과 폴더: $report_directory"
echo '확인용 공연의 가용 좌석 하나에 선점 요청을 보냅니다.'

# 호스트와 같은 사용자로 보고서를 기록하고, 컨테이너 제거 후에도 결과를 보존한다.
# 실시간 웹 서버는 열지 않는다. 짧은 시험은 내장 HTML 자체가 생략될 수 있다.
if docker run --rm --user "$(id -u):$(id -g)" \
  -e "PERFORMANCE_ID=$smoke_performance_id" \
  -e "BASE_URL=${BASE_URL:-http://host.docker.internal:8080}" \
  -e K6_WEB_DASHBOARD=true \
  -e K6_WEB_DASHBOARD_PORT=-1 \
  -e K6_WEB_DASHBOARD_PERIOD=1s \
  -e K6_WEB_DASHBOARD_EXPORT=/results/report.html \
  -v "$project_directory/load-tests:/scripts:ro" \
  -v "$report_directory:/results" \
  grafana/k6:2.3.0 run /scripts/hold-smoke.js 2>&1 | tee "$report_directory/console.log"; then
  run_exit_code=0
else
  run_exit_code=$?
fi

if [[ ! -s "$report_directory/report.html" ]]; then
  echo '내장 HTML이 없어 콘솔 로그 기반 요약 HTML을 생성합니다.'
  python3 "$project_directory/load-tests/render-console-report.py" \
    "$report_directory/console.log" "$report_directory/report.html"
fi
echo "HTML 보고서: $report_directory/report.html"
echo "콘솔 로그: $report_directory/console.log"
exit "$run_exit_code"

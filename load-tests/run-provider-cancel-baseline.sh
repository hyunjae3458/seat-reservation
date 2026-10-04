#!/usr/bin/env bash
# 최초/반복 제공자 취소 이벤트을 분리하여 준비·관측·측정·저장 결과 검사를 실행한다.
set -euo pipefail
mode="${1:-}"
if [[ $# -ne 1 || ( "$mode" != 'pending' && "$mode" != 'approved' && "$mode" != 'repeat' && "$mode" != 'late' ) ]]; then
  echo '사용법: bash load-tests/run-provider-cancel-baseline.sh pending|approved|repeat|late' >&2
  exit 2
fi
project_directory="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
mkdir -p "$project_directory/build/load-tests"
report_directory="$(mktemp -d "$project_directory/build/load-tests/provider-cancel-$mode-baseline-$(date +%Y%m%d-%H%M%S)-XXXXXX")"
run_id="$(basename "$report_directory")"
echo "결과 폴더: $report_directory"
echo "선점 제공자 취소 이벤트 $mode: 200 VU·최초1000건 또는 반복5000건"
python3 "$project_directory/load-tests/prepare-provider-cancel.py" prepare "$report_directory" "$mode"
performance_id="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["performanceId"])' "$report_directory/fixture.json")"
# 관측기는 stop 파일로 종료하고 소유한 프로세스만 기다린다.
observer_pid=''
function stop_observer() {
  touch "$report_directory/observer.stop"
  if [[ -n "$observer_pid" ]]; then wait "$observer_pid" || true; fi
}
trap stop_observer EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
python3 "$project_directory/load-tests/observe-baseline.py" observe "$report_directory" "$performance_id" \
  > "$report_directory/observer.log" 2>&1 &
observer_pid=$!
# 첫 관측 성공을 기다려 DB 관측 없이 부하만 실행되는 것을 막는다.
for attempt in {1..20}; do
  [[ -f "$report_directory/observer.ready" ]] && break
  kill -0 "$observer_pid" 2>/dev/null || { echo 'DB 관측 시작 실패'; exit 1; }
  sleep 1
done
[[ -f "$report_directory/observer.ready" ]] || { echo 'DB 관측 준비 시간 초과'; exit 1; }

sleep 3 # 준비 요청의 카운터가 수집된 뒤 측정을 시작한다.
date +%s > "$report_directory/measurement-start.txt"
if docker run --rm --user "$(id -u):$(id -g)" \
  -e "PERFORMANCE_ID=$performance_id" -e "RUN_ID=$run_id" \
  -e "BASE_URL=${BASE_URL:-http://host.docker.internal:8080}" \
  -e K6_WEB_DASHBOARD=true -e K6_WEB_DASHBOARD_PORT=-1 \
  -e K6_WEB_DASHBOARD_PERIOD=1s -e K6_WEB_DASHBOARD_EXPORT=/results/report.html \
  -v "$project_directory/load-tests:/scripts:ro" -v "$report_directory:/results" \
  grafana/k6:2.3.0 run --console-output /results/requests.log \
  --out json=/results/metrics.json /scripts/provider-cancel-baseline.js 2>&1 | tee "$report_directory/console.log"; then
  run_exit_code=0
else
  run_exit_code=$?
fi
date +%s > "$report_directory/measurement-end.txt"
stop_observer
observer_pid=''
if ! python3 "$project_directory/load-tests/prepare-provider-cancel.py" after "$report_directory" "$mode"; then
  echo '종료 시점 DB 조회 또는 계약 검사 실패. 측정 결과와 별도로 확인이 필요합니다.' >&2
  run_exit_code=1
fi
if [[ -f "$report_directory/observer.error" ]]; then
  echo 'DB 관측 중 오류 발생. observer.log를 확인하세요.' >&2
  run_exit_code=1
fi
# 짧은 시험도 읽을 수 있도록 콘솔 요약을 항상 만들고 내장 보고서와 함께 보존한다.
python3 "$project_directory/load-tests/render-console-report.py" \
  "$report_directory/console.log" "$report_directory/summary.html"
if [[ ! -s "$report_directory/report.html" ]]; then
  cp "$report_directory/summary.html" "$report_directory/report.html"
fi
echo "HTML 보고서: $report_directory/report.html"
echo "결과별 요약: $report_directory/summary.html"
echo '요청별 응답 검증·전후 DB 검사와 내부 지표를 함께 확인하세요.'
echo "$run_exit_code" > "$report_directory/runner-exit-code.txt"
exit "$run_exit_code"
